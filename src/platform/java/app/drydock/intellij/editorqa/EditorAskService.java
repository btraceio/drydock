package app.drydock.intellij.editorqa;

import app.drydock.agent.api.AgentKind;
import app.drydock.agent.api.AgentRegistry;
import app.drydock.app.ApplicationStateStore;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedAgentSession.SessionPurpose;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionWorkspace;
import app.drydock.editorqa.EditorAskClock;
import app.drydock.editorqa.EditorAskCoordinator;
import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskHarnessPolicy;
import app.drydock.editorqa.EditorAskHarnessPolicy.Disabled;
import app.drydock.editorqa.EditorAskHarnessPolicy.Fresh;
import app.drydock.editorqa.EditorAskHistoryStore;
import app.drydock.editorqa.EditorAskLane;
import app.drydock.editorqa.EditorAskLane.Mode;
import app.drydock.editorqa.EditorAskLane.Reservation;
import app.drydock.editorqa.EditorAskLane.WriteOutcome;
import app.drydock.editorqa.EditorAskPorts.Credentials;
import app.drydock.editorqa.EditorAskPorts.Events;
import app.drydock.editorqa.EditorAskPorts.LaunchOutcome;
import app.drydock.editorqa.EditorAskPorts.LaunchRequest;
import app.drydock.editorqa.EditorAskPorts.LaunchResult;
import app.drydock.editorqa.EditorAskPorts.Launcher;
import app.drydock.editorqa.EditorAskPorts.Resumability;
import app.drydock.editorqa.EditorAskPorts.Result;
import app.drydock.editorqa.EditorAskPorts.Settings;
import app.drydock.editorqa.EditorAskPorts.Submission;
import app.drydock.editorqa.EditorAskPorts.Wiring;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.editorqa.EditorAskRecord.Status;
import app.drydock.editorqa.EditorAskRowBinder;
import app.drydock.intellij.editorqa.EditorAskThreads;
import app.drydock.editorqa.transport.PiRpcAskTransport;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.agent.AgentExecutionRegistry;
import app.drydock.intellij.agent.AgentConsoles;
import app.drydock.intellij.editorqa.EditorAskInlayPresenter.Location;
import app.drydock.intellij.review.ReviewBackend;
import app.drydock.intellij.review.ReviewDiffRequests.AskSource;
import app.drydock.intellij.session.DrydockSessionService;
import app.drydock.intellij.settings.DrydockConfigurable;
import app.drydock.intellij.settings.EditorAskSettings;
import app.drydock.intellij.startup.DrydockStartupActivity;
import app.drydock.state.json.JsonValue;
import com.intellij.diff.tools.util.base.DiffViewerBase;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.options.ShowSettingsUtil;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.ProjectActivity;
import com.intellij.openapi.util.Disposer;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import org.jetbrains.annotations.NotNull;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The composition root of "Ask Agent" from a normal editor: the history store,
 * the row binder, the coordinator, the UI model, navigation and the per-project
 * presentation, built by {@code DrydockPluginService.initialize} independently
 * of any review tab. It injects the coordinator as the <em>local</em> router's
 * {@code editor_ask_answer} delegate and routes the coordinator's launches to
 * the asking project's {@link EditorAskLaunchPolicy}. A backend that is absent
 * or not ready refuses the launch with a reason; history stays readable.
 *
 * <p>Lifecycle: {@link #close()} closes intake (the action seam), interrupts
 * uncompleted attempts and drains persistence, each step isolated. A project
 * disposes only its own presentation (presenter, launch policy).</p>
 */
public final class EditorAskService implements AutoCloseable {

    private static final Logger LOG = System.getLogger(EditorAskService.class.getName());
    private static final long POLL_SECONDS = 1;

    /** Where a live execution's policy and row are, by the coordinator's execution id. */
    private record Route(EditorAskLaunchPolicy policy, ManagedSessionId row) {
    }

    private record Attached(EditorAskLaunchPolicy policy, EditorAskInlinePresenter inline,
                            DrydockSessionService sessions) {
    }

    private final EditorAskHistoryStore history;
    private final EditorAskRowBinder rows;
    private final EditorAskUiModel model = new EditorAskUiModel();
    private final EditorAskCoordinator coordinator;
    private final EditorAskNavigation navigation;
    private final ReviewBackend backend;
    private final Supplier<AgentRegistry> registry;
    private final Executor io;
    private final ScheduledExecutorService poller;
    private final RoutedLauncher routed = new RoutedLauncher();
    private final PiRpcAskTransport transport = new PiRpcAskTransport(new TransportHost());
    private final Map<Project, Attached> attached = new ConcurrentHashMap<>();
    private final Map<String, Route> routes = new ConcurrentHashMap<>();
    private final List<Runnable> extraCloseSteps = new ArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final EditorAskAction.Dispatcher dispatcher = this::openDraft;
    /** Answered turns whose agent has not finished: the store never evicts them (T2 active protection). */
    private final Map<String, String> answeredButWorking = new ConcurrentHashMap<>(); // turn id -> checkout root
    private final Set<String> finishing = ConcurrentHashMap.newKeySet();
    private final AgentExecutionRegistry.MarkedExecutionListener markedExecutions = new MarkedExecutions();
    private final Events progressEvents = new TrackingEvents();
    private final EditorAskLaunchPolicy.Events policyEvents = new PolicyEvents();
    private final AtomicBoolean listening = new AtomicBoolean();
    private volatile Project lastAsked;
    private EditorAskCollapseState collapse; // created and read only on the EDT
    /** Viewers with an attached review history; removed when the viewer is disposed. EDT only. */
    private final Set<DiffViewerBase> reviewViewers = new HashSet<>();
    private final EditorAskReviewSetup reviewSetup;

    /**
     * Builds the feature over the loaded catalog and the local backend and, when the
     * backend is there, injects the answer delegate into its router. {@code backend} may be null (a
     * failed build): asks are then refused with a reason.
     */
    public EditorAskService(Path baseDir, ApplicationStateStore catalog, ReviewBackend backend,
                            Supplier<AgentRegistry> registry, Executor io) {
        this(baseDir, catalog, backend, registry, io, null);
    }

    /** Test seam: {@code settings} null = the application's Q&A settings (platform properties). */
    EditorAskService(Path baseDir, ApplicationStateStore catalog, ReviewBackend backend,
                     Supplier<AgentRegistry> registry, Executor io, Settings settings) {
        this.backend = backend;
        this.registry = Objects.requireNonNull(registry, "registry");
        this.io = Objects.requireNonNull(io, "io");
        this.history = new EditorAskHistoryStore(Objects.requireNonNull(baseDir, "baseDir"));
        this.rows = new EditorAskRowBinder(Objects.requireNonNull(catalog, "catalog"), this.history);
        this.reviewSetup = new EditorAskReviewSetup(EditorAskCheckoutResolver.production(), history, model);
        // The rpc transport path accepts its own generation space for answer commits; the
        // session pipeline keeps validating against the MCP credential registry.
        Credentials credentials = (row, generation) -> (backend != null && backend.isCurrentCredential(row, generation))
                || transport.ownsGeneration(row, generation);
        this.coordinator = new EditorAskCoordinator(history, rows,
                new Wiring(new DispatchingLauncher(), settings != null ? settings : new SettingsView(), credentials,
                        progressEvents), EditorAskClock.SYSTEM);
        history.setActiveProtection(this::protectedFromEviction);
        if (backend != null) {
            backend.serveEditorAskAnswer(coordinator,
                    id -> rows.current(id).map(EditorAskLaunchPolicy::marked).orElse(false));
        }
        this.navigation = new EditorAskNavigation(new NavigationSource());
        this.poller = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "drydock-editor-ask-poll");
            thread.setDaemon(true);
            return thread;
        });
        poller.scheduleWithFixedDelay(this::pollQuietly, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
    }

    public EditorAskCoordinator coordinator() {
        return coordinator;
    }

    public EditorAskUiModel model() {
        return model;
    }

    /** Why an ordinary Forget must not remove {@code session}, if it must not. Blocking: background thread only. */
    public Optional<String> forgetProtection(ManagedAgentSession session) {
        return coordinator.forgetProtection(session);
    }

    boolean protectedFromEviction(String id) {
        return answeredButWorking.containsKey(id);
    }

    /** The events the launch policy reports into (test seam, also what projects' policies are built with). */
    EditorAskLaunchPolicy.Events policyEvents() {
        return policyEvents;
    }

    /** The coordinator's progress sink (test seam). */
    Events progressEvents() {
        return progressEvents;
    }

    private void pollQuietly() {
        try {
            for (Attached host : attached.values()) {
                host.policy().pump();
            }
            coordinator.poll();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "editor ask poll failed", e);
        }
    }

    // ---- project presentation ------------------------------------------------------------

    /** Builds the project's presenter and launch policy; disposed with the project. EDT. */
    public void attachProject(Project project, DrydockSessionService sessions) {
        if (closed.get() || project.isDisposed() || attached.containsKey(project)) {
            return;
        }
        // The action is offered only once a window can host the presentation and launches.
        EditorAskAction.install(dispatcher);
        if (listening.compareAndSet(false, true)) {
            AgentExecutionRegistry.getInstance().markedListener(markedExecutions);
        }
        var lifetime = Disposer.newDisposable("editor-ask-project");
        Disposer.register(project, lifetime);
        EditorAskLaunchPolicy policy = new EditorAskLaunchPolicy(sessions, registry, rows,
                id -> backend == null ? OptionalLong.empty() : backend.credentialGeneration(id),
                policyEvents, this::writeTo);
        if (collapse == null) {
            collapse = new EditorAskCollapseState(PropertiesComponent.getInstance());
        }
        EditorAskInlayPresenter presenter = EditorAskInlayPresenter.platform(project, lifetime, model,
                new PresenterSource(), io, collapse);
        EditorAskInlinePresenter inline = new EditorAskInlinePresenter(lifetime, model, presenter, collapse,
                this::submitDraft, this::freezeThread);
        attached.put(project, new Attached(policy, inline, sessions));
        Disposer.register(lifetime, () -> attached.remove(project));
    }

    /**
     * Review viewers own their saved cards/gutter markers; resolve the checkout and digest off the EDT.
     * At most one history is attached to a viewer, however often its processor reports it. EDT.
     */
    public void attachReview(Project project, DiffViewerBase viewer, AskSource source, Document left, Document right) {
        Attached host = attached.get(project);
        if (closed.get() || host == null || viewer.isDisposed() || !reviewViewers.add(viewer)) {
            return;
        }
        Disposer.register(viewer, () -> reviewViewers.remove(viewer));
        new EditorAskReviewHistory(project, viewer, source, left, right, reviewSetup, model, host.inline(), collapse,
                record -> openHistory(project, record), io, this::freezeThread);
    }

    private void openHistory(Project project, EditorAskRecord record) {
        rows.current(record.owner()).ifPresent(row -> navigation.open(project, row.workingDirectory().toString(),
                record.owner(), record.id(), () -> !project.isDisposed()));
    }

    /**
     * Closes a converted thread: every record is marked converted (one-way,
     * durable) and republished, so cards rebuilt from the model show the
     * conversation closed. Off the EDT.
     */
    private void freezeThread(String root, List<EditorAskRecord> records) {
        if (closed.get()) {
            return;
        }
        for (EditorAskRecord record : records) {
            history.update(root, record.id(), EditorAskRecord::withConverted)
                    .thenAccept(updated -> model.recorded(root, updated))
                    .exceptionally(failure -> {
                        LOG.log(Level.WARNING, "freezing ask thread in " + root + " failed", failure);
                        return null;
                    });
        }
    }

    /** The project activity that attaches the presentation once the plugin service is initialized. */
    public static final class ProjectStartup implements ProjectActivity {
        @Override
        public Object execute(@NotNull Project project, @NotNull Continuation<? super Unit> continuation) {
            if (ApplicationManager.getApplication().isUnitTestMode()) {
                return Unit.INSTANCE;   // fixtures install their own seams; the production attach is not theirs
            }
            DrydockPluginService plugin = DrydockPluginService.getInstance();
            plugin.initialization().thenRunAsync(() -> plugin.editorAsk().ifPresent(service -> {
                DrydockSessionService sessions = DrydockStartupActivity.sessions(project);
                ApplicationManager.getApplication().invokeLater(() -> service.attachProject(project, sessions),
                        ModalityState.any(), unused -> project.isDisposed());
            }), plugin.executor()).exceptionally(e -> {
                LOG.log(Level.WARNING, "attaching the editor ask presentation failed", e);
                return null;
            });
            return Unit.INSTANCE;
        }
    }

    // ---- capture hand-off ------------------------------------------------------------------

    /** Opening a draft is UI-only; no session is prepared until the user clicks Ask. */
    private boolean openDraft(EditorAskAction.Draft draft) {
        Attached host = attached.get(draft.project());
        return !closed.get() && host != null && host.inline().open(draft);
    }

    /** EDT entry point for both editor and review blocks; resolve the candidate row and anchor off the EDT. */
    private CompletableFuture<Result> submitDraft(EditorAskAction.Draft draft, String question) {
        Project project = draft.project();
        Attached host = attached.get(project);
        if (closed.get() || host == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Ask Agent is not available in this window"));
        }
        if (!selectionStillMatches(draft)) {
            return CompletableFuture.failedFuture(new IllegalStateException("The selected text changed; select it again"));
        }
        lastAsked = project;
        var where = draft.checkout();
        String root = where.checkout().toString();
        if (finishing.contains(root)) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "This checkout's Q&A session is being finished; ask again once it is gone."));
        }
        return CompletableFuture.supplyAsync(() -> {
            if (EditorAskThreads.convertedAt(history.records(root), where.relativePath(), draft.range().startOffset(),
                    draft.range().endOffset(), draft.selectedText(), draft.side(),
                    EditorAskDiffOrigin.reviewDocument(draft.anchor().get()).orElse(null))) {
                throw new IllegalStateException(
                        "This conversation was converted to a review comment and is closed.");
            }
            return candidateKind();
        }, io)
                .thenCompose(kind -> candidateRow(project, host, where, kind))
                .thenComposeAsync(candidate -> coordinator.submit(new Submission(root,
                        candidate.row().withPurpose(SessionPurpose.EDITOR_QA), where.relativePath(), draft.range(),
                        draft.selectedText(), question, draft.anchor().get(), candidate.catalogRow())), io);
    }

    /** One ask's candidate row and where it is bound: the catalog (pipeline) or only the partition (transport). */
    private record Candidate(ManagedAgentSession row, boolean catalogRow) {
    }

    /**
     * The candidate row of one ask: a catalog row minted by the session
     * service (the pipeline path), or — when the structured transport will
     * serve the launch — a transport row bound to no catalog at all, with
     * its stable per-checkout identity and READ_ONLY posture. The transport
     * decision is read here, at submission, so a checkout switches
     * transports only between turns, never mid-turn.
     */
    private CompletableFuture<Candidate> candidateRow(Project project, Attached host,
                                                      EditorAskCheckoutResolver.Resolution where, AgentKind kind) {
        if (!useTransport(kind)) {
            return host.sessions().prepareSession(where.checkout(), where.catalogRoot(), kind,
                            "Drydock Q&A — " + where.checkout().getFileName(), SessionMode.READ_ONLY)
                    .thenApply(row -> new Candidate(row, true));
        }
        ManagedSessionId id = EditorAskRowBinder.ephemeralId(where.checkout().toString());
        return DrydockStartupActivity.repositories(project).repositoryIdFor(where.checkout())
                .thenApply(repositoryId -> new Candidate(new ManagedAgentSession.Builder(
                        id, repositoryId, "Drydock Q&A — " + where.checkout().getFileName(),
                        AgentBinding.unlaunched(kind, SessionMode.READ_ONLY),
                        SessionWorkspace.inRepository(where.checkout()), Instant.now()).build(), false));
    }

    /** Swing key/button handlers do not hold IntelliJ read access just because they run on the EDT. */
    static boolean selectionStillMatches(EditorAskAction.Draft draft) {
        return ReadAction.compute(() -> {
            var editor = draft.editor();
            var marker = draft.marker();
            if (editor.isDisposed() || !marker.isValid()) {
                return false;
            }
            // The editor already has the document; a file-backed marker would look it up through the VFS.
            CharSequence text = editor.getDocument().getImmutableCharSequence();
            int start = marker.getStartOffset();
            int end = marker.getEndOffset();
            return start >= 0 && end <= text.length() && end - start == draft.selectedText().length()
                    && draft.selectedText().contentEquals(text.subSequence(start, end));
        });
    }

    // ---- finish (confirm-and-delete) -------------------------------------------------------

    /**
     * The confirm-and-delete Finish of a checkout's Q&A row (the dialog is
     * the caller's): the durable history partition is deleted, then the row
     * leaves the catalog through the ordinary Forget, whose retained-history
     * refusal now passes on an empty partition. The deletion runs before the
     * row's removal so a mid-finish crash can strand neither: a surviving
     * row is reusable, a surviving partition blocks only until the next
     * Finish attempt. A question submitted while the finish runs is refused
     * (see {@link #submitDraft}), so the row cannot be re-minted mid-delete.
     * Off the EDT; the confirmation must have been shown by the caller.
     */
    public CompletableFuture<Void> finish(DrydockSessionService sessions, ManagedAgentSession row) {
        String root = row.workingDirectory().toString();
        if (!finishing.add(root)) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "This checkout's Q&A session is already being finished."));
        }
        return CompletableFuture.runAsync(() -> {
            try {
                coordinator.forget(root).join();
                sessions.deleteSession(row.id()).join();
            } finally {
                finishing.remove(root);
            }
        }, io);
    }

    private AgentKind candidateKind() {
        AgentRegistry current = registry.get();
        if (current == null) {
            throw new IllegalStateException("Drydock is still starting.");
        }
        var resolution = EditorAskHarnessPolicy.resolveFresh(EditorAskSettings.harness(), current::isAvailable,
                EditorAskSettings::model);
        if (resolution instanceof Fresh fresh) {
            return fresh.harness();
        }
        throw new IllegalStateException(((Disabled) resolution).reason());
    }

    public static String reason(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && (cause instanceof CompletionException
                || cause instanceof ExecutionException)) {
            cause = cause.getCause();
        }
        return cause.getMessage() == null ? "The question was not sent." : cause.getMessage();
    }

    // ---- launch routing ------------------------------------------------------------------------

    /**
     * Per-launch transport dispatch: a Pi question rides the structured rpc
     * transport when the settings choose it; everything else keeps the
     * session pipeline. The choice is read at launch time, so flipping the
     * setting switches checkouts between turns, never mid-turn.
     */
    private boolean useTransport(AgentKind harness) {
        return harness == AgentKind.PI && EditorAskSettings.transport() == EditorAskSettings.Transport.PI_RPC;
    }

    private final class DispatchingLauncher implements Launcher {
        @Override
        public LaunchResult launch(LaunchRequest request) {
            if (useTransport(request.harness())) {
                return transport.launch(request);
            }
            return routed.launch(request);
        }

        @Override
        public WriteOutcome write(String executionId, long generation, String prompt) {
            if (transport.owns(executionId)) {
                return transport.write(executionId, generation, prompt);
            }
            return routed.write(executionId, generation, prompt);
        }

        @Override
        public boolean shouldRetireBeforeWrite(String executionId, AgentKind kind) {
            return transport.owns(executionId) != useTransport(kind);
        }

        @Override
        public boolean canStopOnTimeout(String executionId) {
            return transport.owns(executionId);
        }

        @Override
        public void stopOnTimeout(String executionId) {
            // The coordinator schedules this off the EDT. Never stop a user-visible terminal here.
            if (transport.owns(executionId)) {
                transport.stop(executionId);
            }
        }

        @Override
        public Resumability verifyConversation(ManagedSessionId row, AgentKind kind, String conversationId) {
            // Resumability is a property of the saved conversation, not today's transport setting.
            if (kind == AgentKind.PI && rows.current(row)
                    .map(current -> transport.verifyConversation(current.workingDirectory().toString(), conversationId))
                    .orElse(Resumability.LOST) == Resumability.EXACT) {
                return Resumability.EXACT;
            }
            return routed.verifyConversation(row, kind, conversationId);
        }

        @Override
        public void stop(String executionId) {
            if (transport.owns(executionId)) {
                transport.stop(executionId);
            } else {
                routed.stop(executionId);
            }
        }
    }

    /** The transport's reports into the service's existing coordinator seams, plus the streamed preview. */
    private final class TransportHost implements PiRpcAskTransport.Host {
        @Override
        public void conversationProven(String root, String executionId, long generation, String conversationId) {
            policyEvents.conversationProven(root, executionId, generation, AgentKind.PI, conversationId);
        }

        @Override
        public void event(String root, String executionId, long generation, EditorAskLane.EventKind kind,
                          String marker, long cursor) {
            policyEvents.observed(root, new EditorAskLane.Event(executionId, generation, kind, marker, cursor));
        }

        @Override
        public void failure(String root, String executionId, long generation, String marker, long cursor,
                            String reason) {
            policyEvents.observed(root,
                    new EditorAskLane.Event(executionId, generation, EditorAskLane.EventKind.ERROR, marker, cursor, reason));
        }

        @Override
        public void answerDelta(String root, String executionId, String marker, String delta) {
            progressEvents.answerDelta(root, marker, delta);
        }

        @Override
        public boolean commit(String root, UUID rowId, long generation, String marker, String answer) {
            return coordinator.commit(new ManagedSessionId(rowId), generation, marker, answer);
        }

        @Override
        public void executionEnded(String root, String executionId, long generation) {
            policyEvents.executionEnded(root, executionId, generation);
        }
    }

    private EditorAskLaunchPolicy policyForNewLaunch() {
        Project asker = lastAsked;
        Attached host = asker == null ? null : attached.get(asker);
        if (host == null) {
            host = attached.values().stream().findFirst().orElse(null);
        }
        return host == null ? null : host.policy();
    }

    private final class RoutedLauncher implements Launcher {
        @Override
        public LaunchResult launch(LaunchRequest request) {
            if (closed.get()) {
                return refused("Drydock is shutting down.");
            }
            if (backend == null || !backend.ready() || !backend.servesEditorAskAnswer()) {
                return refused("The Drydock MCP server is not ready, so the agent could not reach the answer tool."
                        + " The question was not sent; restart the IDE or check the Drydock log.");
            }
            EditorAskLaunchPolicy policy = policyForNewLaunch();
            if (policy == null) {
                return refused("No project window is available to host the Q&A session.");
            }
            AgentExecutionRegistry.getInstance().markDisplayOnly(request.row());
            routes.put(request.executionId(), new Route(policy, request.row()));
            LaunchResult result = policy.launch(request);
            if (result.outcome() == LaunchOutcome.REFUSED) {
                routes.remove(request.executionId());
            }
            return result;
        }

        @Override
        public WriteOutcome write(String executionId, long generation, String prompt) {
            Route route = routes.get(executionId);
            return route == null ? WriteOutcome.REFUSED : route.policy().write(executionId, generation, prompt);
        }

        @Override
        public Resumability verifyConversation(ManagedSessionId row, AgentKind kind, String conversationId) {
            EditorAskLaunchPolicy policy = policyForNewLaunch();
            return policy == null ? Resumability.LOST : policy.verifyConversation(row, kind, conversationId);
        }

        @Override
        public void stop(String executionId) {
            Route route = routes.get(executionId);
            if (route != null) {
                route.policy().stop(executionId);
            }
        }

        private LaunchResult refused(String reason) {
            return new LaunchResult(LaunchOutcome.REFUSED, -1, reason);
        }
    }

    /** The one live write: bound to this launch's route and the registry's current execution of the row. */
    private WriteOutcome writeTo(String executionId, long generation, String prompt) {
        Route route = routes.get(executionId);
        AgentExecutionRegistry live = AgentExecutionRegistry.getInstance();
        if (route == null) {
            return WriteOutcome.REFUSED;
        }
        var execution = live.execution(route.row());
        if (execution.isEmpty()) {
            return WriteOutcome.REFUSED;
        }
        Reservation reservation = new Reservation(executionId, 0, Mode.WRITE, generation,
                AgentExecutionRegistry.executionKey(execution.get()));
        return switch (live.submitAskPrompt(route.row(), prompt, reservation, r -> routes.containsKey(executionId))) {
            case DELIVERED -> WriteOutcome.DELIVERED;
            case REFUSED -> WriteOutcome.REFUSED;
            default -> WriteOutcome.FAILED;
        };
    }

    /** Routes the registry's execution identity (start, end) to the policy that owns the row's launch. */
    private final class MarkedExecutions implements AgentExecutionRegistry.MarkedExecutionListener {
        @Override
        public void started(ManagedSessionId sessionId, String executionKey) {
            attached.values().forEach(host -> host.policy().started(sessionId, executionKey));
        }

        @Override
        public void ended(ManagedSessionId sessionId, String executionKey) {
            attached.values().forEach(host -> host.policy().ended(sessionId, executionKey));
        }
    }

    /** The model's view of progress, plus which answered turns are still being worked on. */
    private final class TrackingEvents implements Events {
        @Override
        public void progress(String root, String id, Status status, String label, String reason) {
            if (status == Status.ANSWERED) {
                answeredButWorking.put(id, root);
            } else {
                answeredButWorking.remove(id);
            }
            model.progress(root, id, status, label, reason);
        }

        @Override
        public void answerDelta(String root, String id, String delta) {
            model.answerDelta(root, id, delta);
        }

        @Override
        public void recorded(String root, EditorAskRecord record) {
            model.recorded(root, record);
        }

        @Override
        public void notice(String root, ManagedSessionId row, String message) {
            model.notice(root, row, message);
        }

        @Override
        public void recoveryError(String root, String message) {
            model.recoveryError(root, message);
        }
    }

    private final class PolicyEvents implements EditorAskLaunchPolicy.Events {
        @Override
        public void executionEnded(String root, String executionId, long generation) {
            routes.remove(executionId);
            answeredButWorking.values().removeIf(root::equals); // only this checkout's turns; its turns are over with the execution; the store may evict again
            coordinator.onExecutionEnded(root, executionId, generation);
        }

        @Override
        public void observed(String root, EditorAskLane.Event event) {
            if (event.kind() == EditorAskLane.EventKind.END || event.kind() == EditorAskLane.EventKind.ERROR) {
                answeredButWorking.remove(event.marker());
            }
            coordinator.onEvent(root, event);
        }

        @Override
        public Optional<String> forgetProtection(ManagedAgentSession session) {
            return EditorAskService.this.forgetProtection(session);
        }

        @Override
        public boolean conversationProven(String root, String executionId, long generation, AgentKind kind,
                                          String conversationId) {
            return coordinator.onConversationProven(root, executionId, generation, kind, conversationId);
        }
    }

    private final class SettingsView implements Settings {
        @Override
        public EditorAskHarnessPolicy.Choice choice() {
            return EditorAskSettings.harness();
        }

        @Override
        public boolean available(AgentKind kind) {
            AgentRegistry current = registry.get();
            return current != null && current.isAvailable(kind);
        }

        @Override
        public Optional<String> model(AgentKind kind) {
            return EditorAskSettings.model(kind);
        }
    }

    // ---- navigation and presenter sources --------------------------------------------------------

    private Project anyProject() {
        Project asker = lastAsked;
        if (asker != null && !asker.isDisposed()) {
            return asker;
        }
        return attached.keySet().stream().filter(p -> !p.isDisposed()).findFirst().orElse(null);
    }

    private CompletableFuture<Result> resubmit(String root, ManagedSessionId row, EditorAskRecord record,
                                               String question) {
        Optional<ManagedAgentSession> current = rows.current(row);
        if (current.isEmpty()) {
            return CompletableFuture.completedFuture(new Result(false, null, -1, null,
                    "The Q&A session no longer exists."));
        }
        return coordinator.submit(new Submission(root, current.get(),
                record == null ? null : record.relativeFile(), record == null ? null : record.range(),
                record == null ? null : record.selectedText(), question,
                record != null && EditorAskDiffOrigin.fromJson(record.anchor()).isPresent() ? record.anchor() : null,
                !rows.isEphemeral(row)));
    }

    private final class NavigationSource implements EditorAskNavigation.Source {
        @Override
        public List<EditorAskRecord> loadHistory(String checkout) {
            return history.records(checkout);
        }

        @Override
        public EditorAskUiModel model() {
            return model;
        }

        @Override
        public EditorAskHistoryPanel.Actions actions(ManagedSessionId session) {
            return new EditorAskHistoryPanel.Actions() {
                @Override
                public void openSettings() {
                    ShowSettingsUtil.getInstance().showSettingsDialog(anyProject(), DrydockConfigurable.class);
                }

                @Override
                public void openSessionTerminal() {
                    Project project = anyProject();
                    if (project != null) {
                        AgentConsoles.focusConsole(project, session);
                    }
                }

                @Override
                public CompletableFuture<Result> retry(EditorAskRecord record) {
                    return CompletableFuture.supplyAsync(() -> rows.current(session), io).thenCompose(row -> row
                            .map(r -> resubmit(r.workingDirectory().toString(), session, record, record.question()))
                            .orElseGet(() -> CompletableFuture.completedFuture(new Result(false, null, -1, null,
                                    "The Q&A session no longer exists."))));
                }
            };
        }

        @Override
        public EditorAskComposerPanel.Sink composer(String checkout, ManagedSessionId session) {
            return question -> CompletableFuture.supplyAsync(() -> rows.current(session), io)
                    .thenCompose(row -> row.isEmpty()
                            ? CompletableFuture.completedFuture(new Result(false, null, -1, null,
                                    "The Q&A session no longer exists."))
                            : coordinator.submit(EditorAskComposerPanel.tabSubmission(checkout, row.get(), question,
                                    !rows.isEphemeral(session))));
        }
    }

    private final class PresenterSource implements EditorAskInlayPresenter.Source {
        private final EditorAskCheckoutResolver resolver = EditorAskCheckoutResolver.production();

        @Override
        public Optional<Location> locate(Path file) {
            if (!(resolver.resolve(file) instanceof EditorAskCheckoutResolver.Resolved resolved)) {
                return Optional.empty();
            }
            String root = resolved.resolution().checkout().toString();
            model.load(root, history.records(root));   // seeds the partition off the EDT, once per checkout
            return Optional.of(new Location(root, resolved.resolution().relativePath()));
        }

        @Override
        public void persistAnchor(String checkout, String id, JsonValue anchor) {
            history.update(checkout, id, record -> record.withAnchor(anchor)).join();
        }

        @Override
        public void openSession(Project project, EditorAskRecord record) {
            openHistory(project, record);
        }
    }

    // ---- shutdown ------------------------------------------------------------------------------------

    /** Test seam: a step run first by {@link #close()}, isolated like every other. */
    void beforeClose(Runnable step) {
        extraCloseSteps.add(step);
    }

    /**
     * Closes intake (the action seam, the poller), interrupts uncompleted attempts and drains
     * persistence, each step isolated so one failure cannot skip the next. Presentation belongs to
     * the projects and is disposed with them; nothing here is retained afterwards.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        List<Runnable> steps = new ArrayList<>(extraCloseSteps);
        steps.add(() -> EditorAskAction.uninstall(dispatcher));
        steps.add(() -> {
            if (listening.get()) {
                AgentExecutionRegistry.getInstance().markedListener(null);
            }
        });
        steps.add(poller::shutdownNow);
        steps.add(coordinator::close);
        steps.add(transport::close);
        steps.add(history::flushPendingSaves);
        steps.add(history::close);
        steps.add(model::close);
        steps.add(() -> {
            routes.clear();
            attached.clear();
        });
        for (Runnable step : steps) {
            try {
                step.run();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "closing the editor ask service step failed", e);
            }
        }
    }
}
