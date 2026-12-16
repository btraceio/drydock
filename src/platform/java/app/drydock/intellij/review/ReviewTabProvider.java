package app.drydock.intellij.review;

import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.PullRequestTarget;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.SessionActivity;
import app.drydock.git.DiffScope;
import app.drydock.git.DiffService;
import app.drydock.git.GitExecutableLocator;
import app.drydock.git.GitStatusService;
import app.drydock.git.NotAGitRepositoryException;
import app.drydock.git.UnifiedDiff;
import app.drydock.git.WorktreeService;
import app.drydock.github.GitHubReviewRequest;
import app.drydock.github.GitHubReviewService;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.DrydockSessionsListener;
import app.drydock.intellij.agent.AgentExecutionRegistry;
import app.drydock.intellij.agent.PromptOutcome;
import app.drydock.intellij.agent.SessionActivityListener;
import app.drydock.intellij.review.workbench.model.FlowModel;
import app.drydock.intellij.review.workbench.model.OutboxModel;
import app.drydock.intellij.review.workbench.model.SectionsModel;
import app.drydock.intellij.review.workbench.model.WorkbenchState;
import app.drydock.intellij.tasks.WorktreeReview;
import app.drydock.review.ChangeGraph;
import app.drydock.review.DiffSelection;
import app.drydock.review.FixTarget;
import app.drydock.review.AnnotationStore;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.ReviewDataSource;
import app.drydock.review.ReviewIntent;
import app.drydock.review.ReviewScope;
import app.drydock.review.Triage;
import app.drydock.review.ReviewVerdict;
import app.drydock.review.Sections;
import app.drydock.review.Severity;
import app.drydock.review.SubmitPlan;
import app.drydock.review.SupersededFindings;
import app.drydock.review.tour.ReviewTour;
import app.drydock.review.tour.TourRecord;
import app.drydock.review.tour.TourStore;

import com.intellij.diff.FrameDiffTool;
import com.intellij.diff.fragments.LineFragment;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import org.jetbrains.annotations.NotNull;

import javax.swing.JComponent;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The review behind the review workbench. It has no window of its own: one instance per project lives in
 * {@link ReviewService}, started the first time the workbench or a review
 * entry point asks for it, and the workbench shows its progress, load status
 * and outbox. The
 * workbench walks the review's hunks in its flow ({@link ReviewWorkbenchFlow},
 * {@link #hostedFlow}): a queue of hunks and a centre that shows one hunk's
 * diff at a time, decorated by its own inlay layer ({@link ReviewDiffInlays},
 * {@link FlowActions#decorator}) with one finding card per unresolved
 * finding of the hunk.
 *
 * <p><strong>Composition.</strong> The tab owns no review logic: the scope
 * comes from {@link ReviewTabScopes}; the snapshot from {@link
 * ReviewTabRefresher} over {@link ReviewTabModel}; a hunk's texts from
 * {@link ReviewContents}, built into a request by {@link
 * ReviewDiffRequests} with fragments from {@link ReviewFragments}; the
 * finding cards' write side is {@link ReviewTriageActions} (T4), wired
 * through {@link TriageCards}; mark/unmark is {@link ReviewVerdictCommands}
 * (navigator toolbar and row menu). The annotation store and diff service
 * are the backend's own (one writer; digests measured by the diff an agent
 * sees). A remote session's loading, selection and lifecycle are delegated
 * to {@link RemoteReviewWorkbenchController}.</p>
 *
 * <p><strong>The selection pipeline.</strong> A navigator selection runs the
 * file's git reads on the plugin's background executor; the EDT
 * continuation builds the titled {@link ReviewDiffRequests.RequestContext},
 * feeds the inlay layer the file's {@link ReviewDiffInlays.Decorations}
 * (every unresolved finding, CONFIRMED and DISMISSED included, so Undo
 * stays reachable) and sends only the current selection's request through
 * {@link ReviewDiffEditor#selection}/{@link ReviewDiffEditor#requestReady}.
 * A build that lands after a newer selection is dropped by the editor and
 * the generation gate ({@link DecorationGate}): a late completion never
 * repaints the previous file, overwrites fresher decorations, or applies
 * another scope's or file's decorations.</p>
 *
 * <p><strong>Gutter navigation.</strong> The opener ({@link
 * ReviewTabOpener}, T8) records a finding target on the project before the
 * window's content exists; a snapshot arrival or a navigator attaching
 * consumes it ({@link ReviewTabOpener#takePendingFinding}) and hands it to
 * every navigator's {@link ReviewTabBrowser#selectFinding}.</p>
 *
 * <p><strong>Threading.</strong> Everything blocking — scope resolution,
 * contents, the diff, digests, store reads, prompt submission — runs on the
 * plugin's background executor or the services' own executors, never the
 * EDT; the EDT receives only Swing work. The first user-triggered load shows
 * the loading placeholder synchronously and every terminal state replaces
 * it — nothing stays stranded (AC22).</p>
 *
 * <p><strong>Coverage.</strong> A project no Drydock session covers shows
 * the no-session status instead of a review (Q8, {@link ReviewTabVisibility}).
 * No {@code <module>} is declared for the
 * diff modules — they stay compile-only ({@code kb/find-263-diff-api-internal}).</p>
 */
final class ReviewTabProvider {

    private static final System.Logger SYS_LOG = System.getLogger(ReviewTabProvider.class.getName());

    /**
     * How long a scope's freshly resolved base stands before the next reload
     * re-reads the PR and re-fetches its base branch. Bounds the gh call a
     * burst of reloads costs to one per minute; the git fetch itself is
     * further governed by GitStatusService's own per-branch throttle.
     */
    private static final Duration BASE_REFRESH_TTL = Duration.ofSeconds(60);

    private final Project project;
    private final DrydockPluginService plugin;

    /** How an ask-to-fix prompt reaches the bound session (P1 {@link AgentExecutionRegistry#submitPrompt}, blocking: never on the EDT); a test seam. */
    private final BiFunction<ManagedSessionId, String, PromptOutcome> promptSubmitter;

    // ---- assembled in start, on the EDT ----
    /** Whether {@link #start} ran since the last {@link #dispose}. */
    private boolean started;
    /** The hunk diffs' decoration layers (EDT only); a comment's composer opens in the one showing its viewer. */
    private final List<ReviewDiffInlays> layers = new ArrayList<>();
    /** The workbench flows showing this review (EDT only); finding and file targets land on them. */
    private final List<ReviewWorkbenchFlow> flows = new ArrayList<>();
    /** The flows' seen and flagged marks, in this project's properties. */
    private final ReviewFlowMarks flowMarks;
    /** The disposal parent of the content's own listeners and the source-editor marks. */
    private Disposable contentParent;
    private DebounceScheduler debounce;
    private boolean sendInFlight;

    // ---- wired on the background load, once the backend is ready ----
    private WorktreeService worktrees;
    private GitStatusService git;
    private ReviewContents contents;
    /** The human verdicts' writer: the finish screen's Approve. Volatile: the flow reads it on the EDT. */
    private volatile ReviewVerdictCommands commands;
    private ReviewTabScopes scopes;
    /** The backend's annotation store; volatile: the store listeners read it from their own threads. */
    private volatile AnnotationStore store;
    /** The finding cards' write side, shared by every hunk diff's inlay layer. */
    private TriageCards cardActions;
    /** The backend's tour store: the agent's tours, the Sections tab's first source. */
    private volatile TourStore tours;
    /** The finding cards' write side; volatile: the card callbacks read it from the EDT. */
    private volatile ReviewTriageActions triage;
    /** Volatile: the file/activity listeners and the Changes link read it from any thread. */
    private volatile ReviewTabRefresher refresher;
    /** Re-resolves the base at reload time; built in {@link #wire} against the backend's gh service. */
    private volatile ReviewBaseRefresher baseRefresher;
    /** Bumped by every {@link #reloadFresh}; only the latest one's base-refresh completion may reload. */
    private final AtomicLong baseRefreshGeneration = new AtomicLong();
    private final AtomicBoolean wired = new AtomicBoolean();
    /** Remote scopes: loading/selection/lifecycle belong to the controller (INV-60); disposed with the content. */
    private volatile RemoteReviewWorkbenchController remote;
    volatile RemoteReviewWorkbenchController.State remoteState;

    /**
     * The live provider of a project's Review content, so the Changes link
     * ({@link ReviewTabOpener}) can ask an existing tab to re-run its diff.
     * Set in {@link #start}, cleared in {@link #dispose}.
     */
    private static final Key<ReviewTabProvider> LIVE_PROVIDER = Key.create("drydock.review.tabProvider");

    /**
     * AC15: set (before the reload) when a shown hunk's file changed after
     * the diff; while set, the reload's LOADING report renders the
     * changed-since state instead of the plain loading text, so the notice
     * is replaced only by the fresh result's terminal state.
     */
    private volatile boolean changedSincePending;
    /** P2-A: the last AC15 mismatch that scheduled an automatic reload, so a repeat is not reloaded again. See {@link MismatchMemo}. */
    private final MismatchMemo mismatchMemo = new MismatchMemo();
    /** The last refresh state rendered (EDT only): a catalog change re-runs a load stranded in NO_SESSION. */
    private ReviewTabStatus lastState = ReviewTabStatus.LOADING;
    /** The workbench Refreshes waiting for the load's terminal state ({@link #refresh}); EDT only. */
    private final List<Runnable> refreshesDone = new ArrayList<>();

    private final AtomicBoolean disposed = new AtomicBoolean();

    // ---- the review workbench (spec §3) ----
    /** The workbench panes fed with every state (EDT only). */
    private final List<WorkbenchView> workbenchViews = new ArrayList<>();
    /** The workbench editors shown every load status (EDT only). */
    private final List<Consumer<Optional<ReviewWorkbenchEditor.LoadStatus>>> statusViews = new ArrayList<>();
    /** The status last rendered, empty once READY (EDT only); a newly attached editor starts from it. */
    private Optional<ReviewWorkbenchEditor.LoadStatus> lastStatus =
            Optional.of(new ReviewWorkbenchEditor.LoadStatus(true, ReviewTabStatus.LOADING.message()));
    /** The file of the hunk a workbench flow shows, if any: the state's selected file. */
    private volatile String shownFile;
    /** The latest workbench state, for a view that attaches after it was built. */
    private volatile WorkbenchState workbenchState;
    /** The queue's Sections | Files tab; set on the EDT, read when the state is rebuilt. */
    private volatile WorkbenchState.SectionsChoice sectionsChoice = WorkbenchState.SectionsChoice.DEFAULT;
    /** The base commit the latest snapshot was built against, null before the first: the sections judge staleness by it. */
    private volatile Optional<String> reviewBase;
    /** The computed sections of one diff, kept while the diff is equal. */
    private volatile ComputedSections computedSections;
    /** The latest pull request description read, for one scope. */
    private volatile PrDescription prDescription;
    /** The scope whose pull request description is being read, if any. */
    private final AtomicReference<String> prDescriptionInFlight = new AtomicReference<>();
    /** The diff whose computed sections are being built, if any. */
    private final AtomicReference<UnifiedDiff> sectionsInFlight = new AtomicReference<>();

    /**
     * The scope's diff root as the project's own files name it
     * ({@link #checkoutRoot}): where the review's paths resolve to
     * project {@code VirtualFile}s. Set off the EDT with the scope.
     */
    private volatile Path checkoutRoot;
    /** The finding marks in this project's source editors, for {@link #editorMarksRoot}; EDT. */
    private ReviewEditorHighlighters editorMarks;
    private Path editorMarksRoot;
    /** The latest resolved scope; every reload targets it. */
    private volatile ReviewScope scope;
    /** The latest snapshot; a finding's or a hunk's file row is looked up in it. */
    private volatile ReviewTabModel.Snapshot snapshot;
    /** The latest selected row (a model FileRow or FindingRow); the commands target it. */
    private volatile Object selectionRow;

    /** The production provider, created by {@link ReviewService}; prompts go through the P1 execution registry. */
    ReviewTabProvider(Project project) {
        this(project, (sessionId, prompt) -> AgentExecutionRegistry.getInstance().submitPrompt(sessionId, prompt));
    }

    /** The testable wiring: the prompt seam is injected, everything else is production. */
    ReviewTabProvider(Project project, BiFunction<ManagedSessionId, String, PromptOutcome> promptSubmitter) {
        this.project = Objects.requireNonNull(project, "project");
        this.plugin = DrydockPluginService.getInstance();
        this.promptSubmitter = Objects.requireNonNull(promptSubmitter, "promptSubmitter");
        this.flowMarks = new ReviewFlowMarks(PropertiesComponent.getInstance(project));
    }

    /**
    /**
     * Starts the live review (EDT): wires its refresh listeners and runs
     * the first load. A second call while started does nothing.
     */
    void start() {
        if (started && !disposed.get()) {
            return; // already running
        }
        started = true;
        disposed.set(false);

        // The finding cards of every hunk diff route through TriageCards —
        // the write side is ReviewTriageActions (T4), reached through the
        // volatile fields wire() fills. Decisions reach the agent as ONE
        // batch (the workbench outbox's Send), so the cards carry no
        // per-finding send at all.
        contentParent = Disposer.newDisposable();
        cardActions = new TriageCards(
                () -> triage, () -> scope, () -> store, this::showCardOutcome);

        debounce = new DebounceScheduler();
        project.putUserData(LIVE_PROVIDER, this);
        subscribeRefreshTriggers(contentParent);

        // AC22 / repository rule: the first user-triggered load shows the
        // loading placeholder synchronously, before any background work is
        // scheduled — the click visibly does something before the result.
        renderStatus(ReviewTabStatus.LOADING, ReviewTabStatus.LOADING.message());
        submitLoad();
    }

    /** Stops the live review: listeners, timers, the source-editor marks and the git handles. Idempotent. */
    void dispose() {
        if (!disposed.compareAndSet(false, true)) {
            return;
        }
        if (project.getUserData(LIVE_PROVIDER) == this) {
            project.putUserData(LIVE_PROVIDER, null);
        }
        // The refresher first: it unregisters both listeners (the store's
        // and the registry's, each isolated) and cancels pending timers, so
        // a late event cannot reach a half-disposed tab.
        ReviewTabRefresher refresher = this.refresher;
        if (refresher != null) {
            refresher.dispose();
        }
        RemoteReviewWorkbenchController remote = this.remote;
        if (remote != null) {
            remote.dispose();
        }
        // The source-editor marks also end with diffParent below; this hop clears the field on the EDT that owns it.
        onEdt(() -> {
            if (editorMarks != null) {
                editorMarks.dispose();
            }
            editorMarks = null;
            editorMarksRoot = null;
        });
        if (contentParent != null) {
            Disposer.dispose(contentParent);
        }
        if (debounce != null) {
            debounce.shutdown();
        }
        closeQuietly(worktrees);
        closeQuietly(git);
        // A clean slate, so a platform re-init of this content rebuilds everything.
        started = false;
        flows.clear(); // each ends with its workbench editor
        layers.clear();
        contentParent = null;
        debounce = null;
        worktrees = null;
        git = null;
        contents = null;
        commands = null;
        scopes = null;
        refresher = null;
        store = null;
        triage = null;
        scope = null;
        snapshot = null;
        shownFile = null;
        changedSincePending = false;
        workbenchViews.clear();
        statusViews.clear();
        workbenchState = null;
        mismatchMemo.reset();
        wired.set(false);
        onEdt(this::finishRefreshes); // no load is left to end them
    }

    // ---- the load path ------------------------------------------------------

    /**
     * Resolves the tab's scope and starts the first refresh. Runs on the
     * plugin's background executor — never the EDT: the scope resolution
     * spawns git. Every outcome ends in a terminal placeholder state (AC22)
     * or the refresher's own loading-to-terminal cycle, so no path leaves
     * the loading placeholder stranded: while the service is still
     * initializing the load re-submits itself on completion rather than
     * declaring a failure it cannot know yet.
     */
    private void load() {
        if (disposed.get()) {
            return;
        }
        ReviewBackend backend = plugin.reviewBackend().orElse(null);
        if (backend == null || !backend.ready()) {
            if (!plugin.initialization().isDone()) {
                plugin.initialization().whenComplete((v, error) -> submitLoad());
                return;
            }
            onEdt(() -> renderStatus(ReviewTabStatus.BACKEND_NOT_READY,
                    ReviewTabStatus.BACKEND_NOT_READY.message()));
            return;
        }
        // The checkout under review: the one a review start recorded for this window (a session's
        // worktree, possibly not this window's own checkout), else the window's own.
        Path base = requestedScope(backend).map(ReviewScope::diffRoot).orElseGet(this::basePath);
        if (base == null || !ReviewTabVisibility.covers(plugin, base)) {
            // Q8: a project no Drydock session covers has nothing to review.
            onEdt(() -> renderStatus(ReviewTabStatus.NO_SESSION, ReviewTabStatus.NO_SESSION.message()));
            return;
        }
        wire(backend);
        scopes.resolve(base, Optional.empty(), ReviewTabOpener.recordedIntent(project)
                .flatMap(ReviewIntent::pullRequestTarget)) // a direct open mints unbound (Q7)
                .whenComplete((resolved, error) -> {
                    if (disposed.get()) {
                        return;
                    }
                    if (error != null) {
                        ReviewTabStatus status = statusOf(error);
                        if (status == ReviewTabStatus.DIFF_FAILED) {
                            SYS_LOG.log(Level.WARNING, "The Review tab could not resolve its scope", error);
                        }
                        ReviewTabStatus state = status;
                        onEdt(() -> renderStatus(state, state.message(error)));
                        return;
                    }
                    // Read at completion, not at the start: a review start that recorded its scope while
                    // this load was resolving must still win over the checkout's other scopes.
                    ReviewScope scope = requestedScope(backend).orElse(resolved);
                    ReviewTabProvider.this.checkoutRoot = checkoutRoot(scope.diffRoot(), basePath(),
                            ReviewTabProvider::realPathOrNull);
                    ReviewTabProvider.this.scope = scope;
                    onEdt(() -> nameWorkbench(scope));
                    // reloadFresh reports LOADING synchronously before any
                    // background work starts, and every outcome of it is
                    // terminal (T11) — the placeholder always clears. The
                    // base is re-resolved even though the scope may have just
                    // been minted: a returning checkout's scope comes from
                    // the registry unchanged (AC19), with a base as old as
                    // the registry entry.
                    reloadFresh(scope);
                });
    }

    /**
     * The scope a review start recorded for this window ({@link ReviewTabOpener#requestedScope}),
     * as the registry holds it now, when it is still registered. It may be another checkout's than
     * the window's: a worktree review session's console is commonly a tab in the main window.
     */
    private Optional<ReviewScope> requestedScope(ReviewBackend backend) {
        return ReviewTabOpener.requestedScope(project)
                .flatMap(requested -> backend.scopeRegistry().byId(requested.id()));
    }

    /**
     * Shows {@code requested}, already recorded on the project, in its live content (EDT): content
     * on that scope reloads it; content on another scope, or with none yet, re-runs its load, which
     * adopts the recorded scope. Without live content, the content's own first load adopts it.
     */
    static void showRequestedScope(Project project, ReviewScope requested) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        if (provider == null || provider.disposed.get()) {
            SYS_LOG.log(Level.INFO, "No live review in " + project.getName()
                    + "; its first load shows the requested scope");
            return;
        }
        ReviewScope current = provider.scope;
        if (current != null && current.id().equals(requested.id())) {
            provider.userReload();
            return;
        }
        provider.renderStatus(ReviewTabStatus.LOADING, ReviewTabStatus.LOADING.message());
        provider.submitLoad();
    }

    /** Selects a remote session's review through the controller, created once and fenced by it. */
    void selectRemote(ReviewDataSource source, ReviewTabRefresher.Scheduler scheduler, ManagedSessionId session,
                      String selection) {
        RemoteReviewWorkbenchController c = remote;
        if (c == null) {
            c = remote = new RemoteReviewWorkbenchController(source, scheduler, state -> remoteState = state);
        }
        c.select(session, selection);
        if (disposed.get()) {
            c.dispose(); // disposed concurrently: fence what was just started
        }
    }

    /**
     * Builds the tab's review wiring against the ready backend — once. The
     * annotation store and the diff service are the backend's own
     * instances; the read-only git services ({@link WorktreeService},
     * {@link GitStatusService}) are this tab's own (the backend exposes
     * no accessors for them), closed in {@link #dispose}.
     */
    private void wire(ReviewBackend backend) {
        if (!wired.compareAndSet(false, true)) {
            return;
        }
        AnnotationStore annotations = backend.annotationStore();
        store = annotations;
        tours = backend.tourStore();
        worktrees = new WorktreeService();
        git = new GitStatusService();
        contents = new ReviewContents(new GitExecutableLocator(), git);
        commands = new ReviewVerdictCommands(backend.diffService(), git, annotations, plugin.executor());
        // The finding cards' write side (T4): every store mutation and the
        // prompt submission run on the plugin's executor; the submitter seam
        // is the P1 registry path injected at construction.
        triage = new ReviewTriageActions(annotations, plugin.executor(), promptSubmitter,
                Clock.systemDefaultZone());
        Supplier<List<ManagedAgentSession>> sessions =
                () -> ReviewTabVisibility.sessions(plugin);
        scopes = new ReviewTabScopes(worktrees, git, backend.scopeRegistry(), sessions);
        baseRefresher = new ReviewBaseRefresher(git,
                (root, number) -> backend.pullRequests().pullRequestDetail(root, Optional.empty(), number),
                backend.scopeRegistry(), BASE_REFRESH_TTL);
        ReviewTabRefresher refresher = new ReviewTabRefresher(
                plugin.executor(),
                debounce,
                scope -> backend.diffService().diff(scope.diffRoot(), scope.diffScope(), scope.base(),
                        DiffService.REVIEW_CONTEXT_LINES),
                // The base commit's git rev-parse runs once per reload; the
                // marks path reuses the cached value and spawns no git (AC21).
                contents::baseCommit,
                (scope, diff, baseCommit) -> {
                    reviewBase = baseCommit;
                    return new ReviewTabModel.Inputs(
                            diff,
                            annotations.forScope(scope.id()),
                            annotations.verdictsFor(scope.id()),
                            baseCommit);
                },
                ReviewTabModel::snapshot,
                this::snapshotArrived,
                (state, text) -> onEdt(() -> refreshStatus(state, text)));
        this.refresher = refresher;
        // The two refresh listeners (T11): putVerdict fires with a null key,
        // so neither can filter — both coalesce into one marks recompute.
        // A hunk diff's finding cards listen to the store themselves
        // (FlowActions#decorator).
        refresher.onDispose(annotations.addChangeListener(key -> {
            refresher.marksChanged();
        }));
        refresher.onDispose(backend.scopeRegistry().addChangeListener(scopeId -> {
            // The registry's copy is the truth: a session that starts reviewing this checkout after
            // the tab resolved its scope binds it there (the scope's id is the same), and every send
            // reads the session from this field.
            adopted(this.scope, scopeId, backend.scopeRegistry()::byId).ifPresent(updated -> {
                this.scope = updated;
                submitWorkbenchState();
            });
            refresher.marksChanged();
        }));
        // A posted or merged tour regroups the queue's Sections tab.
        refresher.onDispose(backend.tourStore().addChangeListener(scopeId -> {
            ReviewScope current = this.scope;
            if (current != null && current.id().equals(scopeId)) {
                submitWorkbenchState();
            }
        }));
    }

    /**
     * The registry's copy of {@code current} after a change to scope
     * {@code changedId} (pure): present only when the change is to the
     * scope this content shows and the registry still holds it. The copy is
     * the truth: a session that binds this checkout's scope after the
     * content resolved it is recorded there, under the same id.
     */
    static Optional<ReviewScope> adopted(ReviewScope current, String changedId,
                                         Function<String, Optional<ReviewScope>> byId) {
        return current != null && current.id().equals(changedId) ? byId.apply(changedId) : Optional.empty();
    }

    // ---- the source-editor marks --------------------------------------------

    /**
     * Repaints the source-editor marks for {@code rows} (spec §2, "Round
     * trip"): the model is built here, off the EDT, from the snapshot's file
     * diffs and the scope's findings, and applied on the EDT. The layer is
     * created for the checkout root the review's paths resolve under, and
     * recreated when that root changes; it ends with the content.
     */
    private void refreshEditorMarks(ReviewTabModel.Snapshot rows) {
        ReviewScope current = scope;
        AnnotationStore annotations = store;
        Path root = checkoutRoot;
        if (current == null || annotations == null || root == null) {
            return;
        }
        UnifiedDiff diff = new UnifiedDiff(rows.files().stream().map(ReviewTabModel.FileRow::diff).toList());
        ReviewEditorMarkModel model = ReviewEditorMarkModel.of(diff, annotations.forScope(current.id()));
        onEdt(() -> {
            Disposable parent = contentParent;
            if (disposed.get() || parent == null) {
                return;
            }
            if (editorMarks == null || !root.equals(editorMarksRoot)) {
                if (editorMarks != null) {
                    editorMarks.dispose();
                }
                editorMarks = ReviewEditorHighlighters.platform(project, root, parent);
                editorMarksRoot = root;
            }
            editorMarks.applyModel(model);
        });
    }

    // ---- snapshots and status (the EDT half) --------------------------------

    /**
     * The refresher's snapshot consumer: stores first, repaints the
     * source-editor marks, rebuilds the workbench state, then renders on the
     * EDT — and consumes the opener's pending finding target (T8/T9) once
     * the snapshot is stored, so a gutter click that beat the content's
     * first load still lands on the finding.
     */
    private void snapshotArrived(ReviewTabModel.Snapshot snapshot) {
        this.snapshot = snapshot;
        refreshEditorMarks(snapshot);
        rebuildWorkbenchState();
        onEdt(() -> {
            if (!disposed.get()) {
                // A pending edit is aimed at a hunk of the diff it was aimed at; a reload can
                // move it, and a composer opening on the wrong hunk is worse than a lost edit.
                pendingEdit = null;
                consumePendingFindingTarget();
            }
        });
    }

    /**
     * The gutter-navigation half of the opener's contract (T8/T9): after a
     * snapshot lands, or a workbench flow attaches, the pending target the
     * opener recorded is taken from the project and every workbench flow
     * shows the hunk the finding starts on. With no flow attached the
     * target stays pending: the opener opens the workbench, whose flow
     * takes it. The take is the consumption: found or stale, the target is
     * spent exactly once, and a stale one (a finding the snapshot no longer
     * lists) changes nothing.
     *
     * <p>A pending file target ({@link ReviewTabOpener#openFile}, a source
     * editor's "Back to review") is taken the same way once a snapshot is
     * here: the flows show the hunk at its line, else the file's first hunk.
     * A file the review no longer lists spends the target and changes
     * nothing.</p>
     */
    private void consumePendingFindingTarget() {
        ReviewTabModel.Snapshot rows = snapshot;
        if (flows.isEmpty() || disposed.get() || rows == null) {
            return; // the targets wait for a flow and for the snapshot that lists their files
        }
        List<ReviewWorkbenchFlow> targets = List.copyOf(flows);
        consumeTarget(ReviewTabOpener.takePendingFinding(project), (file, findingId) ->
                findingStart(rows, file, findingId).ifPresent(key -> {
                    for (ReviewWorkbenchFlow flow : targets) {
                        flow.showLine(file, key);
                    }
                }));
        ReviewTabOpener.takePendingFile(project).flatMap(target -> fileAt(rows, target)).ifPresent(at -> {
            for (ReviewWorkbenchFlow flow : targets) {
                flow.showLine(at.file().path(), at.scrollKey());
            }
        });
    }

    /** The start key of the finding with {@code findingId} in {@code file}'s row (pure); none when not listed. */
    static Optional<String> findingStart(ReviewTabModel.Snapshot rows, String file, String findingId) {
        return rows.files().stream().filter(row -> row.path().equals(file))
                .flatMap(row -> row.findings().stream())
                .filter(finding -> finding.id().equals(findingId))
                .map(ReviewTabModel.FindingRow::startKey)
                .findFirst();
    }

    /** {@code target}'s file in {@code rows}, at its line (pure); none when the review no longer lists it. */
    static Optional<FileAt> fileAt(ReviewTabModel.Snapshot rows, ReviewTabOpener.FileTarget target) {
        return rows.files().stream().filter(row -> row.path().equals(target.filePath())).findFirst()
                .map(row -> new FileAt(row, target.scrollKey()));
    }

    /**
     * The pure consumption half of the pending-target handoff: a recorded
     * target selects its finding; no target selects nothing. Separate from
     * the Swing half so the handoff (target spent exactly once, exact
     * file/finding forwarded) is testable headless.
     */
    static void consumeTarget(Optional<ReviewTabOpener.FindingTarget> pending,
                              BiConsumer<String, String> selectFinding) {
        Objects.requireNonNull(pending, "pending");
        Objects.requireNonNull(selectFinding, "selectFinding");
        pending.ifPresent(target -> selectFinding.accept(target.filePath(), target.findingId()));
    }

    /**
     * The refresher's status callback (EDT): a LOADING report while the
     * AC15 changed-since notice is pending keeps the notice on screen; any
     * terminal state — the fresh result — replaces it.
     */
    private void refreshStatus(ReviewTabStatus state, String text) {
        boolean changedSince = changedSincePending;
        if (state != ReviewTabStatus.LOADING) {
            changedSincePending = false;
        }
        renderStatus(state, ReviewTabStatus.placeholderText(state, text, changedSince));
    }

    /**
     * Renders a state's text; READY clears the placeholder outright (AC22).
     * Any state but LOADING ends the load, so it also ends the workbench
     * Refreshes waiting for it. EDT only.
     */
    private void renderStatus(ReviewTabStatus state, String text) {
        lastState = state;
        lastStatus = loadStatus(state, text);
        for (Consumer<Optional<ReviewWorkbenchEditor.LoadStatus>> view : List.copyOf(statusViews)) {
            view.accept(lastStatus);
        }
        if (state != ReviewTabStatus.LOADING) {
            finishRefreshes();
        }
    }

    /** What the workbench says for a load state (pure): nothing once READY, else the state's text. */
    static Optional<ReviewWorkbenchEditor.LoadStatus> loadStatus(ReviewTabStatus state, String text) {
        if (state == ReviewTabStatus.READY || text == null || text.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new ReviewWorkbenchEditor.LoadStatus(state == ReviewTabStatus.LOADING, text));
    }

    /**
     * Shows {@code project}'s live review's load status in a workbench editor until {@code parent}
     * is disposed, starting with the current one. False when the project has no live Review content. EDT.
     */
    static boolean hostedStatus(Project project, Disposable parent,
                                Consumer<Optional<ReviewWorkbenchEditor.LoadStatus>> view) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        if (provider == null || provider.disposed.get()) {
            return false;
        }
        provider.statusViews.add(view);
        Disposer.register(parent, () -> provider.statusViews.remove(view));
        view.accept(provider.lastStatus);
        return true;
    }

    /** Runs and forgets every waiting workbench Refresh's {@code done}. EDT only. */
    private void finishRefreshes() {
        List<Runnable> done = List.copyOf(refreshesDone);
        refreshesDone.clear();
        for (Runnable run : done) {
            run.run();
        }
    }


    /**
     * The checkout file a request's right side may be backed by (pure): the
     * file under the scope's {@link ReviewScope#diffRoot()}. Empty for a
     * deleted file, and for a {@link DiffScope#BASE} scope with no worktree
     * of its own, whose diff root is another checkout. Whether the file
     * really backs the side is decided later, by comparing its document with
     * the reviewed text ({@link ReviewDiffContents#choose}); a base scope's
     * right side is {@code HEAD}, so it is file-backed only while the
     * checkout matches {@code HEAD}.
     */
    static Optional<Path> worktreeFileOf(ReviewScope scope, Path root, UnifiedDiff.FileDiff file) {
        if ("D".equals(file.kind())
                || (scope.diffScope() == DiffScope.BASE && scope.worktree().isEmpty())) {
            return Optional.empty();
        }
        return Optional.of(root.resolve(file.path()));
    }

    /**
     * The root the review's paths resolve under (pure over {@code real}):
     * the project's own base path when it is the same directory as the
     * scope's diff root, the diff root otherwise. Git reports the diff root
     * by its real path ({@code /private/tmp/...} on macOS) while the project
     * may name it through a symlink ({@code /tmp/...}); the VFS gives the two
     * spellings different {@code VirtualFile}s, so a review file resolved
     * under the diff root would not be the project's file: not in a search
     * scope over project files, and not the document the user edits.
     */
    static Path checkoutRoot(Path diffRoot, Path projectBase, UnaryOperator<Path> real) {
        if (projectBase == null) {
            return diffRoot;
        }
        Path realDiffRoot = real.apply(diffRoot);
        return realDiffRoot != null && realDiffRoot.equals(real.apply(projectBase)) ? projectBase : diffRoot;
    }

    /** The checkout root for {@code scope}: the resolved one, or the scope's diff root before it is known. */
    private Path rootFor(ReviewScope scope) {
        Path root = checkoutRoot;
        return root == null ? scope.diffRoot() : root;
    }

    /** {@link Path#toRealPath()}, or null when the path cannot be resolved. File I/O: never on the EDT. */
    private static Path realPathOrNull(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return null;
        }
    }

    /** {@code file} with only its hunk {@code hunkIndex} (pure); none when the index is out of range. */
    static UnifiedDiff.FileDiff onlyHunk(UnifiedDiff.FileDiff file, int hunkIndex) {
        List<UnifiedDiff.Hunk> hunks = hunkIndex >= 0 && hunkIndex < file.hunks().size()
                ? List.of(file.hunks().get(hunkIndex))
                : List.of();
        return new UnifiedDiff.FileDiff(file.path(), file.kind(), file.insertions(), file.deletions(), file.staged(),
                file.untracked(), hunks, file.oldPath());
    }

    /**
     * A hunk diff's decorations (pure): every unresolved finding of the file
     * whose home is this hunk ({@link #homeHunk}), CONFIRMED and DISMISSED
     * included so their card's links (Undo, or the reviewer's own comment's
     * lane links and Delete) stay reachable. A finding on one of the hunk's rows
     * places exactly; one anchored to a line no hunk shows (agents may
     * anchor out-of-diff code or a line the diff since moved) is still
     * shown, on its nearest hunk, at the hunk's fallback with the drift hint
     * - never silently dropped. The row keys and the fallback are the
     * hunk's own.
     */
    static ReviewDiffInlays.Decorations hunkDecorations(ReviewTabModel.FileRow row, int hunkIndex,
                                                        List<ReviewAnnotation> scopeFindings) {
        UnifiedDiff.FileDiff hunkOnly = onlyHunk(row.diff(), hunkIndex);
        Set<String> rowKeys = new LinkedHashSet<>();
        for (UnifiedDiff.Hunk hunk : hunkOnly.hunks()) {
            for (UnifiedDiff.Line line : hunk.lines()) {
                rowKeys.add(line.lineKey());
            }
        }
        List<ReviewAnnotation> onHunk = scopeFindings.stream()
                .filter(finding -> finding.file().equals(row.path()) && !finding.resolved())
                .filter(finding -> homeHunk(row.diff(), finding.startKey()) == hunkIndex)
                .toList();
        return new ReviewDiffInlays.Decorations(row.path(), rowKeys,
                ReviewFindingPlacement.firstHunkFallback(hunkOnly), onHunk);
    }

    /**
     * The hunk of {@code file} a finding anchored at {@code key} is shown on
     * (pure): the hunk holding that row; else the hunk nearest to its line
     * on the key's side (the earlier one on a tie); else, for a key that
     * does not parse or a side no hunk has lines on, the first hunk. -1 for
     * a file without hunks.
     */
    static int homeHunk(UnifiedDiff.FileDiff file, String key) {
        List<UnifiedDiff.Hunk> hunks = file.hunks();
        if (hunks.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < hunks.size(); i++) {
            for (UnifiedDiff.Line line : hunks.get(i).lines()) {
                if (line.lineKey().equals(key)) {
                    return i;
                }
            }
        }
        if (key == null || key.length() < 2 || (key.charAt(0) != 'n' && key.charAt(0) != 'o')) {
            return 0;
        }
        int target;
        try {
            target = Integer.parseInt(key.substring(1));
        } catch (NumberFormatException e) {
            return 0;
        }
        char side = key.charAt(0);
        int best = 0;
        long bestDistance = Long.MAX_VALUE;
        for (int i = 0; i < hunks.size(); i++) {
            long distance = distance(hunks.get(i), side, target);
            if (distance < bestDistance) {
                best = i;
                bestDistance = distance;
            }
        }
        return best;
    }

    /** How far {@code target} is from {@code hunk}'s lines on {@code side} (pure); max when it has none there. */
    private static long distance(UnifiedDiff.Hunk hunk, char side, int target) {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (UnifiedDiff.Line line : hunk.lines()) {
            String key = line.lineKey();
            if (key.length() > 1 && key.charAt(0) == side) {
                try {
                    int number = Integer.parseInt(key.substring(1));
                    min = Math.min(min, number);
                    max = Math.max(max, number);
                } catch (NumberFormatException e) {
                    // a malformed row key gives this hunk no position on the side
                }
            }
        }
        if (min == Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return target < min ? min - target : target > max ? target - max : 0;
    }

    /**
     * A file selected at one of its lines: what a source editor's "Back to
     * review" asks for (the hunk's first changed row). The flows show the
     * hunk that holds {@code scrollKey}.
     */
    record FileAt(ReviewTabModel.FileRow file, String scrollKey) {
        FileAt {
            Objects.requireNonNull(file, "file");
            Objects.requireNonNull(scrollKey, "scrollKey");
        }
    }

    // ---- the finding cards' write side --------------------------------------

    /**
     * Shows one card outcome on the EDT: a warning for outcomes the human
     * caused or can act on (no session, a refusal, a missing finding), an
     * error for failures. Production maps these to the platform's dialogs;
     * tests record them.
     */
    private void showCardOutcome(TriageCards.Notice notice, String text) {
        if (disposed.get()) {
            return;
        }
        if (notice == TriageCards.Notice.WARNING) {
            Messages.showWarningDialog(project, text, "Drydock Review");
        } else {
            Messages.showErrorDialog(project, text, "Drydock Review");
        }
    }


    /** One scope's pull request description, as read from gh (empty when it has none or gh failed). */
    private record PrDescription(String scopeId, Optional<String> text) {
    }

    /**
     * The pull request's description for a PR review (off the EDT): read
     * from gh once per scope on the plugin's executor, the state rebuilt
     * when it arrives; none while it is being read, and none for a local
     * review.
     */
    private Optional<String> prDescriptionOf(ReviewScope scope) {
        if (scope.pr().isEmpty()) {
            return Optional.empty();
        }
        PrDescription cached = prDescription;
        if (cached != null && cached.scopeId().equals(scope.id())) {
            return cached.text();
        }
        ReviewBackend backend = plugin.reviewBackend().orElse(null);
        if (backend != null && !scope.id().equals(prDescriptionInFlight.getAndSet(scope.id()))) {
            backend.pullRequests().pullRequestBody(scope.diffRoot(), scope.pr().get().number(),
                            scope.explicitPullRequest().map(PullRequestTarget::repository))
                    .whenComplete((text, error) -> {
                        prDescription = new PrDescription(scope.id(), error == null ? text : Optional.empty());
                        prDescriptionInFlight.compareAndSet(scope.id(), null);
                        if (!disposed.get()) {
                            submitWorkbenchState();
                        }
                    });
        }
        return Optional.empty();
    }

    /** The notification group a posted review is reported in. */
    static final String REVIEW_NOTIFICATIONS = "Drydock review";

    /** What the pre-submit checks found: why gh cannot post, the fresh-head note, GitHub's diff of the PR (null when unread). */
    private record SubmitChecks(Optional<String> unavailable, String note, UnifiedDiff freshDiff,
                                boolean ownPullRequest) {
    }

    /**
     * The PR lane's Submit Review (EDT): the gh check, the fresh-head check
     * and GitHub's own diff of the PR, off the EDT, then the submit dialog
     * over the plan -- built against GitHub's diff, so a comment GitHub
     * would refuse (a context line outside its 3-line hunks, a range across
     * two of its hunks, a line a newer push displaced) is listed as not
     * posting instead of failing the whole review; only when that diff
     * cannot be read is it built against the reviewed diff, with a note.
     * Completes with the message to show when no dialog opens, empty when
     * it did.
     */
    CompletableFuture<Optional<String>> openSubmit() {
        ReviewScope current = scope;
        ReviewBackend backend = plugin.reviewBackend().orElse(null);
        ReviewTabModel.Snapshot rows = snapshot;
        AnnotationStore annotations = store;
        GitStatusService gitStatus = git;
        if (current == null || backend == null || rows == null || annotations == null || gitStatus == null) {
            return CompletableFuture.completedFuture(Optional.of(STILL_LOADING));
        }
        if (current.pr().isEmpty()) {
            return CompletableFuture.completedFuture(Optional.of("This review is not a pull request review."));
        }
        int number = current.pr().get().number();
        Path root = current.diffRoot();
        GitHubReviewService reviews = backend.reviews();
        UnifiedDiff reviewed = new UnifiedDiff(rows.files().stream().map(ReviewTabModel.FileRow::diff).toList());
        CompletableFuture<SubmitChecks> checks = reviews.unavailableReason(root).thenCompose(reason -> {
            if (reason.isPresent()) {
                return CompletableFuture.completedFuture(new SubmitChecks(reason, "", null, false));
            }
            return CompletableFuture.supplyAsync(() -> {
                Optional<String> remote = reviews.currentHeadSha(root, number, current.explicitPullRequest()).join();
                Optional<String> local = gitStatus.commitForRefBlocking(current.worktree().orElse(root), "HEAD");
                PrSubmission.FreshHead head = PrSubmission.classify(remote, local);
                boolean own = reviews.authoredByViewer(root, number, current.explicitPullRequest()).join()
                        .orElse(false);
                // GitHub takes an inline comment only on a line of its own diff of the PR, whose
                // context (3 lines) and hunk boundaries differ from the diff as reviewed (12 lines of
                // context), and refuses the whole review over one comment outside it. So anchors are
                // always checked against GitHub's diff, whether or not the head moved.
                Optional<String> diffText = reviews.pullRequestDiff(root, number, current.explicitPullRequest()).join();
                if (diffText.isEmpty()) {
                    return new SubmitChecks(Optional.empty(),
                            PrSubmission.FreshHead.uncertain("the pull request's diff could not be read").note(), null,
                            own);
                }
                return new SubmitChecks(Optional.empty(), head.note(), DiffService.parseUnified(diffText.get()), own);
            }, plugin.executor());
        });
        return checks.thenApply(found -> {
            List<ReviewAnnotation> findings = annotations.forScope(current.id());
            List<ReviewVerdict.Decision> decisions = PrSubmission.decisions(annotations.verdictsFor(current.id()));
            SubmitPlan plan = found.freshDiff() == null
                    ? SubmitPlan.of(findings, decisions, PrSubmission.diffIndex(reviewed, "this diff"),
                            PrSubmission.lineText(reviewed))
                    : SubmitPlan.of(findings, decisions, PrSubmission.diffIndex(found.freshDiff(),
                            "the pull request's diff on GitHub"));
            onEdt(() -> {
                if (disposed.get() || project.isDisposed()) {
                    return;
                }
                new ReviewSubmitDialog(project, number, plan, found.unavailable(), found.note(),
                        SubmitPlan.untriagedCount(findings), found.ownPullRequest(),
                        (finalPlan, edited, overridden, event, summary) -> post(current, number,
                                finalPlan.withBodies(edited).withBodyFallback(PrSubmission.overriddenNotes(overridden,
                                        annotations.forScope(current.id()), PrSubmission.lineText(reviewed))),
                                edited, event, summary)).show();
            });
            return Optional.<String>empty();
        }).exceptionally(error -> Optional.of("Could not check GitHub: " + rootMessage(error)));
    }

    /**
     * Posts the review and, only when GitHub took it, records the post
     * ({@link PrSubmission#recordPosted}) and reports its URL. A rejected or
     * unavailable post mutates nothing and completes with its message.
     */
    private CompletableFuture<Optional<String>> post(ReviewScope current, int number, SubmitPlan plan,
                                                     Map<ReviewAnnotation.Key, String> edited,
                                                     GitHubReviewRequest.Event event, String summary) {
        ReviewBackend backend = plugin.reviewBackend().orElse(null);
        AnnotationStore annotations = store;
        if (backend == null || annotations == null) {
            return CompletableFuture.completedFuture(Optional.of(STILL_LOADING));
        }
        GitHubReviewService reviews = backend.reviews();
        String body = plan.composeBody(summary);
        return current.explicitPullRequest().map(target -> reviews.submit(current.diffRoot(), target, event, body, plan.comments()))
                .orElseGet(() -> reviews.submit(current.diffRoot(), number, event, body, plan.comments()))
                .thenApply(outcome -> switch (outcome) {
                    case GitHubReviewService.Posted posted -> {
                        PrSubmission.recordPosted(annotations, current.id(), plan, edited, Instant.now());
                        onEdt(() -> NotificationGroupManager.getInstance().getNotificationGroup(REVIEW_NOTIFICATIONS)
                                .createNotification("Review posted on PR #" + number, posted.reviewUrl(),
                                        NotificationType.INFORMATION)
                                .notify(project));
                        yield Optional.<String>empty();
                    }
                    case GitHubReviewService.Rejected rejected -> Optional.of(rejected.message());
                    case GitHubReviewService.Unavailable unavailable -> Optional.of(unavailable.message());
                });
    }

    /** The IDE property a scope's "Fixes land on" choice is remembered under, keyed by the scope's id. */
    static final String FIXES_LAND_ON_KEY = "drydock.review.fixesLandOnSubPr.";

    /** Whether a pull request review's fixes land on a stacked sub-PR (remembered per scope). Any thread. */
    private boolean stackedSubPr(ReviewScope scope) {
        return scope.pr().isPresent()
                && PropertiesComponent.getInstance(project).getBoolean(FIXES_LAND_ON_KEY + scope.id(), false);
    }

    /** Where the scope's fixes land: a stacked sub-PR of its pull request, when chosen; its own branch otherwise. */
    private FixTarget fixTarget(ReviewScope scope) {
        return stackedSubPr(scope)
                ? new FixTarget.StackedSubPr(scope.pr().orElseThrow().number())
                : FixTarget.SAME_BRANCH;
    }

    /** The outbox's "Fixes land on" choice (EDT): remembered for the scope, then the state is rebuilt. */
    private void fixesLandOn(boolean stacked) {
        ReviewScope current = scope;
        if (current == null || current.pr().isEmpty()) {
            return;
        }
        PropertiesComponent.getInstance(project).setValue(FIXES_LAND_ON_KEY + current.id(), stacked, false);
        submitWorkbenchState();
    }

    /** What the outbox says while another send is running. */
    static final String SEND_RUNNING = "A send to the agent is already running; nothing else was sent.";
    /** What the outbox says when a send was delivered. */
    static final String SEND_DELIVERED = "Sent to the agent. The findings move to Done.";

    /**
     * The one send to the bound session (EDT): the workbench outbox's Send
     * comes here, and one in-flight flag keeps a
     * second send from starting while one runs. Completes, never
     * exceptionally, with the outcome's message for the caller to show --
     * empty only when nothing needs saying.
     */
    CompletableFuture<Optional<TriageCards.Surfaced>> sendToSession() {
        ReviewTriageActions actions = triage;
        ReviewScope current = scope;
        if (actions == null || current == null) {
            return CompletableFuture.completedFuture(
                    Optional.of(new TriageCards.Surfaced(TriageCards.Notice.WARNING, STILL_LOADING)));
        }
        if (sendInFlight) {
            return CompletableFuture.completedFuture(
                    Optional.of(new TriageCards.Surfaced(TriageCards.Notice.WARNING, SEND_RUNNING)));
        }
        sendInFlight = true;
        CompletableFuture<Optional<TriageCards.Surfaced>> result = new CompletableFuture<>();
        try {
            actions.sendDecisions(current, subjectOf(current), fixTarget(current)).whenComplete((outcome, error) -> onEdt(() -> {
                sendInFlight = false;
                if (error != null) {
                    result.complete(Optional.of(new TriageCards.Surfaced(TriageCards.Notice.ERROR,
                            "Sending the decisions to the agent failed: " + rootMessage(error))));
                    return;
                }
                result.complete(Optional.ofNullable(TriageCards.fixOutcome(outcome.state())));
            }));
        } catch (RuntimeException e) {
            // The scheduling itself was rejected: no future exists, so the flag clears here.
            sendInFlight = false;
            result.complete(Optional.of(new TriageCards.Surfaced(TriageCards.Notice.ERROR,
                    "Sending the decisions to the agent failed: " + rootMessage(e))));
        }
        return result;
    }


    /**
     * The hand-off's subject (pure): the pull request when the scope
     * carries one, else the checkout directory's name.
     */
    /** The review's mode (pure): a scope that carries a pull request is reviewed as the pull request (spec §8). */
    static WorkbenchState.Mode modeOf(ReviewScope scope) {
        return scope.pr().isPresent() ? WorkbenchState.Mode.PR : WorkbenchState.Mode.LOCAL;
    }

    static String subjectOf(ReviewScope scope) {
        return scope.pr()
                .map(pr -> "PR #" + pr.number())
                .orElseGet(() -> String.valueOf(scope.diffRoot().getFileName()));
    }

    /** Explains which comparison was used when the declared PR base could not be confirmed. */
    static Optional<String> baseNoticeOf(ReviewScope scope) {
        return scope.baseOrigin().flatMap(origin -> switch (origin) {
            case PULL_REQUEST_STALE -> Optional.of(
                    "the base branch could not be fetched; the diff is measured against its"
                            + " last-known state and may include already-merged work");
            case PULL_REQUEST_PIN_UNREFRESHED -> Optional.of(
                    "the base branch could not be refreshed; the diff is pinned to the exact listed"
                            + " pull request commit available locally");
            case PULL_REQUEST_UNCONFIRMED -> Optional.of(
                    "the listed pull request base commit is unavailable locally; the diff is measured against "
                            + scope.base() + " and may not match the pull request");
            case PULL_REQUEST_FALLBACK -> Optional.of(
                    "the declared pull request base is unavailable; the diff is measured against "
                            + scope.base() + " instead and may include already-merged work");
            case PULL_REQUEST, PULL_REQUEST_PINNED, FORKED_FROM, DEFAULT_UNMEASURED -> Optional.empty();
        });
    }

    /**
     * The card factory for the scope's shape: in a pull-request review a
     * card also offers Confirm Post and a confirmed finding says which lane
     * it waits in; a local review has only the session to hand a finding to.
     * The wrapper runs on the EDT at decoration time, where the volatile
     * scope read is fine.
     */
    private ReviewDiffInlays.CardFactory labeledCards(ReviewDiffInlays.CardFactory cards) {
        return (finding, driftHint) -> {
            JComponent component = cards.card(finding, driftHint);
            ReviewScope current = scope;
            if (component instanceof FindingInlayCard card) {
                card.setPullRequestReview(current != null && current.pr().isPresent());
            }
            return component;
        };
    }

    /**
     * The card callbacks' wiring (T9): every card button hands its finding
     * to {@link ReviewTriageActions} — all store mutation and the prompt
     * submission run there, on the injected executor — and every
     * completion, success, refusal, failure or a missing finding included,
     * clears the card's progress on the EDT and surfaces what happened
     * distinctly, without blocking. The write side is reached through the
     * injected suppliers (the production instance's are the provider's
     * volatile fields, filled by {@code wire()}); the agent hand-off is not
     * here at all — decisions reach the agent as one batch through the
     * workbench outbox's Send, never one prompt per click. A {@link RuntimeException}
     * thrown synchronously while an action's work is being scheduled —
     * an executor rejecting, the one case no future ever sees — completes
     * the card and surfaces the ERROR with the root cause the same way, so
     * no card is ever left busy and no failure escapes into the diff's
     * UI. An {@link Error} is not an operational failure: it is never
     * converted into a dialog (that would swallow it) — the card clears
     * and the Error is rethrown, so it propagates to its caller and the
     * executor's own uncaught handling instead of dying in the UI.
     */
    static final class TriageCards implements ReviewDiffInlays.CardActions {

        /** How strongly an outcome must be surfaced; the production surface maps it to a dialog. */
        enum Notice { WARNING, ERROR }

        /** Shows one outcome's message; always called on the EDT. */
        interface Surface {
            void show(Notice notice, String text);
        }

        /** One outcome's message: how strongly to surface it, and its never-blank text. */
        record Surfaced(Notice notice, String text) {
            Surfaced {
                Objects.requireNonNull(notice, "notice");
                if (text == null || text.isBlank()) {
                    throw new IllegalArgumentException("an outcome message is never blank");
                }
            }
        }

        private final Supplier<ReviewTriageActions> triage;
        private final Supplier<ReviewScope> scope;
        private final Supplier<AnnotationStore> store;
        private final Surface surface;

        /** The failure messages, one prefix per action: synchronous scheduling rejections and asynchronous failures surface the same words. */
        private static final String UPDATING_FAILED = "Updating the finding failed: ";
        private static final String COMMENT_FAILED = "Saving the comment failed: ";
        private static final String CHALLENGE_FAILED = "Asking the agent failed: ";
        private static final String DELETE_FAILED = "Deleting the comment failed: ";

        TriageCards(Supplier<ReviewTriageActions> triage, Supplier<ReviewScope> scope,
                    Supplier<AnnotationStore> store, Surface surface) {
            this.triage = Objects.requireNonNull(triage, "triage");
            this.scope = Objects.requireNonNull(scope, "scope");
            this.store = Objects.requireNonNull(store, "store");
            this.surface = Objects.requireNonNull(surface, "surface");
        }

        @Override
        public void confirm(ReviewAnnotation.Key key, FindingInlayCard card) {
            ReviewTriageActions actions = triage.get();
            if (actions == null) {
                onEdt(card::complete);
                return;
            }
            schedule(card, UPDATING_FAILED, () -> actions.confirm(key),
                    (updated, error) -> reportTriage(card, updated, error));
        }

        @Override
        public void dismiss(ReviewAnnotation.Key key, FindingInlayCard card) {
            ReviewTriageActions actions = triage.get();
            if (actions == null) {
                onEdt(card::complete);
                return;
            }
            schedule(card, UPDATING_FAILED, () -> actions.dismiss(key),
                    (updated, error) -> reportTriage(card, updated, error));
        }

        @Override
        public void undo(ReviewAnnotation.Key key, FindingInlayCard card) {
            ReviewTriageActions actions = triage.get();
            if (actions == null) {
                onEdt(card::complete);
                return;
            }
            schedule(card, UPDATING_FAILED, () -> actions.undo(key),
                    (updated, error) -> reportTriage(card, updated, error));
        }

        @Override
        public void comment(ReviewAnnotation.Key key, FindingInlayCard card, String text) {
            ReviewTriageActions actions = triage.get();
            if (actions == null) {
                onEdt(card::complete);
                return;
            }
            schedule(card, COMMENT_FAILED, () -> actions.comment(key, text),
                    (outcome, error) -> reportComment(card, outcome, error));
        }

        @Override
        public void requestFix(ReviewAnnotation.Key key, FindingInlayCard card) {
            ReviewTriageActions actions = triage.get();
            if (actions == null) {
                onEdt(card::complete);
                return;
            }
            schedule(card, UPDATING_FAILED, () -> actions.requestFix(key),
                    (updated, error) -> reportTriage(card, updated, error));
        }

        @Override
        public void requestPost(ReviewAnnotation.Key key, FindingInlayCard card) {
            ReviewTriageActions actions = triage.get();
            if (actions == null) {
                onEdt(card::complete);
                return;
            }
            schedule(card, UPDATING_FAILED, () -> actions.requestPost(key),
                    (updated, error) -> reportTriage(card, updated, error));
        }

        /**
         * A deleted comment needs no message: the store change drops its
         * card. A comment that was not deleted -- gone already, or no longer
         * a draft since the card was drawn ({@link ReviewTriageActions#isDraft})
         * -- is said.
         */
        @Override
        public void delete(ReviewAnnotation.Key key, FindingInlayCard card) {
            ReviewTriageActions actions = triage.get();
            if (actions == null) {
                onEdt(card::complete);
                return;
            }
            schedule(card, DELETE_FAILED, () -> actions.delete(key), (removed, error) -> {
                card.complete();
                if (error != null) {
                    surface.show(Notice.ERROR, DELETE_FAILED + rootMessage(error));
                } else if (removed.isEmpty()) {
                    surface.show(Notice.WARNING, NOT_DELETED);
                }
            });
        }

        /**
         * The question is appended to the finding's thread and the scope's
         * session is asked to answer it. A delivered question needs no
         * message (the thread shows it, and later the answer); every way it
         * was not delivered is said, since the card alone cannot show it.
         */
        @Override
        public void challenge(ReviewAnnotation.Key key, FindingInlayCard card, String text) {
            ReviewTriageActions actions = triage.get();
            ReviewScope current = scope.get();
            if (actions == null || current == null) {
                onEdt(card::complete);
                return;
            }
            schedule(card, CHALLENGE_FAILED, () -> actions.challenge(key, text, current), (outcome, error) -> {
                card.complete();
                if (error != null) {
                    surface.show(Notice.ERROR, CHALLENGE_FAILED + rootMessage(error));
                } else if (outcome.state() != ReviewTriageActions.ChallengeOutcome.State.DELIVERED) {
                    challengeMessage(outcome.state()).ifPresent(message -> surface.show(Notice.WARNING, message));
                }
            });
        }

        /**
         * Schedules one card action through its future-supplier and hands
         * the future's typed outcome to its reporter: creating the future
         * itself schedules the work ({@link ReviewTriageActions} runs
         * everything on its executor), and an executor that rejects
         * synchronously throws before any {@code whenComplete} exists — so
         * the supplier runs under a catch that completes the card and
         * surfaces the ERROR with the root cause, exactly as the future's
         * own exceptional completion would be. An {@link Error} is not an
         * operational failure and is never converted into a dialog — that
         * would swallow it: the card clears (synchronously on the EDT,
         * scheduled from a worker) and the Error is rethrown to the
         * caller, so an Error raised inside the store-reader task's
         * {@code askToFix} propagates out of the task instead of dying in
         * a dialog.
         */
        private <T> void schedule(FindingInlayCard card, String failure,
                                  Supplier<CompletableFuture<T>> action,
                                  BiConsumer<T, Throwable> report) {
            CompletableFuture<T> future;
            try {
                future = action.get();
            } catch (RuntimeException e) {
                Throwable thrown = e;
                onEdt(() -> {
                    card.complete();
                    surface.show(Notice.ERROR, failure + rootMessage(thrown));
                });
                return;
            } catch (Error e) {
                onEdt(card::complete);
                throw e;
            }
            future.whenComplete((outcome, error) -> onEdt(() -> report.accept(outcome, error)));
        }

        /** The triage completions: confirm, dismiss, undo, request fix, post to PR. */
        private void reportTriage(FindingInlayCard card, Optional<ReviewAnnotation> updated,
                                 Throwable error) {
            card.complete();
            if (error != null) {
                surface.show(Notice.ERROR, UPDATING_FAILED + rootMessage(error));
                return;
            }
            if (updated.isEmpty()) {
                // The card was stale — the finding left the store; the
                // rebuild drops the card, the human is told why it went.
                surface.show(Notice.WARNING, "This finding no longer exists.");
            }
            // A successful update needs no message: the store change
            // rebuilds the card from the fresh triage state.
        }

        /** The comment completion; see {@link #comment}. */
        private void reportComment(FindingInlayCard card, ReviewTriageActions.CommentOutcome outcome,
                                   Throwable error) {
            card.complete();
            if (error != null) {
                surface.show(Notice.ERROR, COMMENT_FAILED + rootMessage(error));
                return;
            }
            switch (outcome.state()) {
                // APPENDED: the store change rebuilds the card with the thread.
                case APPENDED, BLANK -> { } // BLANK is unreachable: the card never submits a blank comment
                case MISSING -> surface.show(Notice.WARNING,
                        "This finding no longer exists; the comment was not saved.");
            }
        }

        /**
         * The message a decisions hand-off outcome surfaces (pure): a
         * delivered prompt needs none — the store change rebuild shows the
         * SENT state — while no-session, an empty batch, a refusal and a
         * failed write are distinct, never-blank messages; only the failed
         * write is an error, the rest are states the human chose or can act
         * on.
         */
        static Surfaced fixOutcome(ReviewTriageActions.FixOutcome.State state) {
            return switch (state) {
                case DELIVERED -> null;
                case NO_SESSION -> new Surfaced(Notice.WARNING,
                        "No agent session is bound to this review scope; nothing was sent.");
                case EMPTY -> new Surfaced(Notice.WARNING,
                        "Nothing was left to hand over; nothing was sent.");
                case REFUSED -> new Surfaced(Notice.WARNING,
                        "The agent session refused the prompt; nothing was sent and nothing was marked.");
                case FAILED -> new Surfaced(Notice.ERROR,
                        "Sending the prompt to the agent failed; nothing was sent and nothing was marked.");
            };
        }

        /** The cause behind a future's wrapper, never the wrapper itself; never blank. */
        private static String rootMessage(Throwable failure) {
            Throwable t = failure;
            while (t instanceof CompletionException && t.getCause() != null) {
                t = t.getCause();
            }
            String message = t.getMessage();
            return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
        }

        private static void onEdt(Runnable runnable) {
            ReviewTabProvider.onEdt(runnable);
        }
    }

    /**
     * The one-line diagnosis of a failure, never blank: the message, or
     * the type when the failure carries none.
     */
    static String rootMessage(Throwable failure) {
        Throwable t = failure;
        while (t instanceof CompletionException && t.getCause() != null) {
            t = t.getCause();
        }
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }

    // ---- refresh triggers (spec "Refresh", AC21) -----------------------------

    /**
     * File changes re-run the diff: VFS changes under the tab's checkout
     * (git's own directory excluded — a diff touching the index must not
     * trigger itself), and the end of a covering agent's turn (the edge
     * {@code HostedFileRefresher} also rides — an agent's edits are done
     * then, even where no VFS refresh has seen them yet). Both are
     * event-driven: they save no documents (Q9 is for user-triggered loads)
     * and go through {@link ReviewTabRefresher#reload}, which debounces a
     * burst into one run and keeps at most one diff in flight. The
     * connections live on the diff parent, disposed with the content.
     */
    private void subscribeRefreshTriggers(Disposable parent) {
        project.getMessageBus().connect(parent).subscribe(VirtualFileManager.VFS_CHANGES, new BulkFileListener() {
            @Override
            public void after(@NotNull List<? extends VFileEvent> events) {
                filesChanged(events);
            }
        });
        ApplicationManager.getApplication().getMessageBus().connect(parent)
                .subscribe(SessionActivityListener.TOPIC, (SessionActivityListener) this::activityChanged);
        // The PR-review flow opens a worktree's window before its session
        // registers, so a tab opened in that gap renders NO_SESSION and
        // nothing else re-ran the load: the coverage check reads the
        // in-memory session list, which nothing else in the tab watches.
        // The catalog's change topic is exactly that gap's signal -- a
        // stranded NO_SESSION re-runs the load (which finds the session and
        // proceeds); a tab already showing a scope ignores the event, since
        // its live updates come from the store and activity listeners.
        ApplicationManager.getApplication().getMessageBus().connect(parent)
                .subscribe(DrydockSessionsListener.TOPIC, this::sessionCatalogChanged);
    }

    /** The durable session catalog changed (any thread): maybe a stranded NO_SESSION can now load. */
    private void sessionCatalogChanged() {
        onEdt(() -> {
            if (disposed.get()) {
                return;
            }
            // lastState is EDT-confined; reading it here keeps the check
            // against the same value renderStatus wrote. Re-running a load
            // that is not stranded is harmless but wasteful, so only the
            // stranded state re-runs it.
            if (lastState == ReviewTabStatus.NO_SESSION) {
                submitLoad();
            }
        });
    }

    /** VFS listener (EDT or a write-action thread): memory only, then a debounced reload. */
    private void filesChanged(List<? extends VFileEvent> events) {
        ReviewScope scope = this.scope;
        ReviewTabRefresher refresher = this.refresher;
        if (disposed.get() || scope == null || refresher == null) {
            return; // nothing loaded yet: the pending first load reads fresh state
        }
        Path root = scope.diffRoot().toAbsolutePath().normalize();
        for (VFileEvent event : events) {
            if (underCheckout(root, event.getPath())) {
                mismatchMemo.reset(); // a genuine change: a mismatch may again mean new content
                reloadFresh(scope);
                return;
            }
        }
    }

    /** Whether {@code path} lies in {@code root}'s working tree and outside any {@code .git} directory. Lexical. */
    static boolean underCheckout(Path root, String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        Path candidate;
        try {
            candidate = Path.of(path).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return false;
        }
        if (!candidate.startsWith(root)) {
            return false;
        }
        for (Path element : root.relativize(candidate)) {
            if (element.toString().equals(".git")) {
                return false;
            }
        }
        return true;
    }

    /**
     * P2-A: the AC15 mismatch memo. Some files can never match git's diff
     * text — a symlink (git shows the link target; the working-tree read
     * follows it), a file behind {@code ident}/{@code filter} (git-lfs) or
     * {@code working-tree-encoding} attributes, a lone-CR file (git splits
     * lines on LF only) — so the AC15 content check fails them on every
     * selection. Unchecked, that fed the loop: mismatch → reload → tree
     * rebuild → re-select → mismatch, re-running the diff about every
     * {@value ReviewTabRefresher#RELOAD_DEBOUNCE_MS} ms while the file
     * stayed selected.
     *
     * <p>The memo records the file and both contents of the mismatch that
     * scheduled a reload; an automatic reload is scheduled only for a
     * failure that differs from the memoized one. A genuine change signal
     * — a file change, a turn end, a manual Refresh, or a fresh matching
     * selection — resets it ({@link #reset()}), and a real content change
     * fails the equality check on its own. Pure decision logic, no platform
     * class, so the policy is testable headless; synchronized because the
     * request executor writes it and any listener thread may clear it.</p>
     */
    static final class MismatchMemo {

        /** The mismatch that scheduled the last automatic reload: its bar for the next. */
        private record Failed(String path, String left, String right) { }

        private Failed failed;

        /**
         * Whether an automatic reload should still be scheduled for this
         * mismatch, recording it as the bar the next must differ from.
         * Exactly one reload per identical failure: the first call records
         * and answers {@code true}; a repeat of the same file with the same
         * contents on both sides answers {@code false} until
         * {@link #reset()}.
         */
        synchronized boolean schedulesReload(String path, String left, String right) {
            if (failed != null && failed.path().equals(path)
                    && failed.left().equals(left) && failed.right().equals(right)) {
                return false;
            }
            failed = new Failed(path, left, right);
            return true;
        }

        /** Clears the memo: a genuine change signal arrived, so a mismatch may again schedule a reload. */
        synchronized void reset() {
            failed = null;
        }
    }

    /**
     * Activity listener (any thread): a covering session leaving BUSY ended
     * its turn — its edits are done, so the diff re-runs (debounced).
     */
    private void activityChanged(ManagedSessionId sessionId, Optional<SessionActivity> activity) {
        ReviewScope scope = this.scope;
        ReviewTabRefresher refresher = this.refresher;
        if (disposed.get() || scope == null || refresher == null
                || activity.isEmpty() || activity.get() == SessionActivity.BUSY) {
            return;
        }
        Path root = scope.diffRoot().toAbsolutePath().normalize();
        for (ManagedAgentSession session : ReviewTabVisibility.sessions(plugin)) {
            if (session.id().equals(sessionId)
                    && session.workingDirectory().toAbsolutePath().normalize().equals(root)) {
                mismatchMemo.reset(); // the turn's edits are done: a mismatch may again mean new content
                reloadFresh(scope);
                return;
            }
        }
    }

    /**
     * The Changes link's re-run (Q9 user-triggered load): saves open
     * documents on the EDT, then re-runs the diff of the live tab's scope.
     * A tab whose first load has not resolved its scope yet has nothing to
     * re-run — that load reads fresh state. EDT.
     */
    // ---- the review workbench (spec §3) -------------------------------------

    /** A workbench pane fed with every new {@link WorkbenchState}. EDT. */
    interface WorkbenchView {
        void render(WorkbenchState state);
    }

    /**
     * Rebuilds the workbench state from the latest snapshot and the
     * workbench's own choices, the flow's queue included, then pushes it to
     * the attached views on the EDT. Off the EDT: it runs on the snapshot's
     * thread or the plugin's executor, never on the EDT itself.
     */
    private void rebuildWorkbenchState() {
        ReviewTabModel.Snapshot current = this.snapshot;
        ReviewScope scope = this.scope;
        if (current == null || scope == null || disposed.get()) {
            return;
        }
        AnnotationStore annotations = this.store;
        List<ReviewAnnotation> findings = annotations == null ? List.of() : annotations.forScope(scope.id());
        List<ReviewVerdict> verdicts = annotations == null ? List.of() : annotations.verdictsFor(scope.id());
        Optional<String> base = this.reviewBase;
        WorkbenchState state = WorkbenchState.of(subjectOf(scope), modeOf(scope), current,
                WorkbenchState.Filter.ALL, Optional.ofNullable(shownFile), WorkbenchState.View.CHANGES_ONLY,
                findings,
                sectionsOf(scope, current, verdicts, findings), sectionsChoice,
                SectionsModel.approvedDigests(verdicts, base == null ? Optional.empty() : base))
                .withOutbox(OutboxModel.snapshot(findings, scope.sessionId().isPresent(), scope.pr().isPresent())
                        .withStackedSubPr(stackedSubPr(scope)))
                .withPrDescription(prDescriptionOf(scope))
                .withBaseNotice(baseNoticeOf(scope));
        workbenchState = state;
        onEdt(() -> {
            if (disposed.get()) {
                return;
            }
            for (WorkbenchView view : List.copyOf(workbenchViews)) {
                view.render(state);
            }
        });
    }

    /** {@link Sections#of} for one diff; empty when the change graph could not be built. */
    private record ComputedSections(UnifiedDiff diff, List<Sections.Section> sections) {
    }

    /**
     * The queue's sections (off the EDT): the scope's stored
     * tour, else the computed sections, over the files {@code shown} lists
     * (the Files tab's: its untracked IDE files are left out here too), with
     * the base commit the latest snapshot used. The change graph parses
     * every changed file, so it is built once per diff and only while there
     * is no tour; a parse failure costs the computed sections, never the
     * state.
     */
    private SectionsModel.Snapshot sectionsOf(ReviewScope scope, ReviewTabModel.Snapshot shown,
                                              List<ReviewVerdict> verdicts, List<ReviewAnnotation> findings) {
        Optional<String> base = this.reviewBase;
        if (base == null) {
            return SectionsModel.Snapshot.EMPTY;
        }
        UnifiedDiff diff = new UnifiedDiff(shown.files().stream().map(ReviewTabModel.FileRow::diff).toList());
        TourStore tourStore = this.tours;
        Optional<ReviewTour> tour = tourStore == null
                ? Optional.empty()
                : tourStore.forScope(scope.id()).map(TourRecord::tour);
        List<Sections.Section> computed = tour.isPresent() ? List.of() : computedSections(diff);
        return SectionsModel.of(diff, tour, computed, verdicts, findings, base);
    }

    /**
     * The computed sections of {@code diff}, or none while they are being
     * built: the build runs once per diff on the plugin's executor, so a
     * large diff's parse never holds up the panes, and its completion
     * rebuilds the state.
     */
    private List<Sections.Section> computedSections(UnifiedDiff diff) {
        ComputedSections cached = this.computedSections;
        // Equal, not identical: the diff is rebuilt from the snapshot's rows on every state.
        if (cached != null && cached.diff().equals(diff)) {
            return cached.sections();
        }
        if (!diff.equals(sectionsInFlight.getAndSet(diff))) {
            try {
                plugin.executor().execute(() -> buildComputedSections(diff));
            } catch (RejectedExecutionException e) {
                // The plugin is shutting down: nothing is left to show the sections.
            }
        }
        return List.of();
    }

    private void buildComputedSections(UnifiedDiff diff) {
        List<Sections.Section> sections;
        try {
            sections = Sections.of(diff, ChangeGraph.of(diff));
        } catch (RuntimeException e) {
            SYS_LOG.log(Level.WARNING, "The review's change graph could not be built; the workbench shows no "
                    + "computed sections: " + e.getMessage(), e);
            sections = List.of();
        }
        computedSections = new ComputedSections(diff, sections);
        sectionsInFlight.compareAndSet(diff, null);
        if (!disposed.get()) {
            submitWorkbenchState();
        }
    }

    private void submitWorkbenchState() {
        try {
            plugin.executor().execute(this::rebuildWorkbenchState);
        } catch (RejectedExecutionException e) {
            // The plugin is shutting down: nothing is left to render the state.
        }
    }

    /** Attaches a workbench view until {@code parent} is disposed, and renders the current state into it. EDT. */
    private void attachWorkbenchView(WorkbenchView view, Disposable parent) {
        workbenchViews.add(view);
        Disposer.register(parent, () -> workbenchViews.remove(view));
        WorkbenchState current = workbenchState;
        if (current != null) {
            view.render(current);
        }
    }

    /** The queue's Sections | Files switch (EDT): remembered, then the state is rebuilt off the EDT. */
    private void workbenchTabChanged(WorkbenchState.Navigator tab) {
        sectionsChoice = new WorkbenchState.SectionsChoice(Optional.of(tab), sectionsChoice.section());
        submitWorkbenchState();
    }


    /** What a card's owner says when a finding is no longer in the store. */
    static final String FINDING_GONE = "The finding is gone: the review changed since it was shown.";
    /** What an action says before the review's backend is wired. */
    static final String STILL_LOADING = "The review is still loading: nothing was changed.";

    /** The text for a challenge outcome (pure); empty when there is nothing to report. */
    static Optional<String> challengeMessage(ReviewTriageActions.ChallengeOutcome.State state) {
        return switch (state) {
            case DELIVERED -> Optional.of("Asked the agent. Its answer will appear in the thread.");
            case BLANK -> Optional.empty();
            case NO_SESSION -> Optional.of("No agent session is bound to this review: nothing was sent.");
            case MISSING -> Optional.of(FINDING_GONE);
            case REFUSED -> Optional.of("The agent's session did not take the question. Your comment is kept.");
            case FAILED -> Optional.of("Sending the question failed. Your comment is kept.");
        };
    }

    /** The scope of {@code project}'s live review, once one is loaded. Any thread. */
    static Optional<ReviewScope> liveScope(Project project) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        return provider == null || provider.disposed.get() ? Optional.empty() : Optional.ofNullable(provider.scope);
    }

    /**
     * Shows a finding the review lists (a take's red flag): every workbench
     * flow moves to the hunk the finding starts on. Nothing happens for a
     * finding the review no longer lists. EDT.
     */
    private void showFinding(String findingId) {
        ReviewTabModel.Snapshot rows = snapshot;
        if (rows == null) {
            return;
        }
        for (ReviewTabModel.FileRow file : rows.files()) {
            for (ReviewTabModel.FindingRow finding : file.findings()) {
                if (finding.id().equals(findingId)) {
                    showLine(file.path(), finding.startKey());
                    return;
                }
            }
        }
    }

    /** Every workbench flow shows the hunk of {@code file} that holds {@code lineKey}. EDT. */
    private void showLine(String file, String lineKey) {
        for (ReviewWorkbenchFlow flow : List.copyOf(flows)) {
            flow.showLine(file, lineKey);
        }
    }

    /**
     * The outbox's session lane over the live review for a new workbench
     * editor, rendered from every {@link WorkbenchState} until
     * {@code parent} is disposed. Its Send goes through
     * {@link #sendToSession}. Empty when the
     * project has no live Review content. EDT.
     */
    static Optional<JComponent> hostedOutbox(Project project, Disposable parent) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        if (provider == null || provider.disposed.get()) {
            return Optional.empty();
        }
        ReviewWorkbenchOutbox outbox = new ReviewWorkbenchOutbox(new ReviewWorkbenchOutbox.Actions() {
            @Override
            public CompletableFuture<Optional<String>> send() {
                return provider.sendToSession().thenApply(
                        message -> Optional.of(message.map(TriageCards.Surfaced::text).orElse(SEND_DELIVERED)));
            }

            @Override
            public void fixesLandOn(boolean stackedSubPr) {
                provider.fixesLandOn(stackedSubPr);
            }

            @Override
            public CompletableFuture<Optional<String>> submitReview() {
                return provider.openSubmit();
            }

            @Override
            public void showFinding(ReviewAnnotation finding) {
                provider.showLine(finding.file(), finding.startKey());
            }

            @Override
            public CompletableFuture<Optional<String>> route(ReviewAnnotation finding, boolean toPr) {
                ReviewTriageActions actions = provider.triage;
                return actions == null ? CompletableFuture.completedFuture(Optional.of(STILL_LOADING))
                        : actions.route(finding.key(), toPr).thenApply(ReviewTabProvider::goneIfEmpty);
            }

            @Override
            public CompletableFuture<Optional<String>> delete(ReviewAnnotation finding) {
                ReviewTriageActions actions = provider.triage;
                return actions == null ? CompletableFuture.completedFuture(Optional.of(STILL_LOADING))
                        : actions.delete(finding.key()).thenApply(removed -> removed.isEmpty()
                                ? Optional.of(NOT_DELETED) : Optional.<String>empty());
            }

            @Override
            public Optional<String> edit(ReviewAnnotation finding) {
                return provider.editComment(finding);
            }
        });
        provider.attachWorkbenchView(outbox::render, parent);
        return Optional.of(outbox);
    }

    /** The refusal for a change whose finding left the store meanwhile; empty when the change landed. */
    private static Optional<String> goneIfEmpty(Optional<ReviewAnnotation> updated) {
        return updated.isEmpty() ? Optional.of(FINDING_GONE) : Optional.empty();
    }

    /**
     * The flow review over the live review for a new workbench editor: its
     * controller, fed every {@link WorkbenchState} until {@code parent} is
     * disposed, and its centre, disposed with {@code parent}. A pending
     * finding or file target goes to it. Empty when the project has no live
     * Review content. EDT.
     */
    static Optional<ReviewWorkbenchEditor.HostedFlow> hostedFlow(Project project, Disposable parent) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        if (provider == null || provider.disposed.get()) {
            return Optional.empty();
        }
        ReviewWorkbenchFlow flow = new ReviewWorkbenchFlow(
                () -> Optional.ofNullable(provider.scope).map(ReviewScope::id), provider.flowMarks,
                provider::workbenchTabChanged,
                hunk -> provider.new FlowActions().approve(List.of(hunk.digest())));
        ReviewWorkbenchFlowView centre = new ReviewWorkbenchFlowView(project, flow, provider.new FlowActions());
        Disposer.register(parent, centre);
        flow.addListener(() -> provider.flowMoved(flow));
        provider.attachWorkbenchView(flow::render, parent);
        provider.flows.add(flow);
        Disposer.register(parent, () -> provider.flows.remove(flow));
        provider.consumePendingFindingTarget();
        return Optional.of(new ReviewWorkbenchEditor.HostedFlow(flow, centre));
    }

    /**
     * A flow showed another hunk (EDT): when its file differs from the one
     * recorded, the state is rebuilt with it as the selected file. The
     * finish screen keeps the last file.
     */
    private void flowMoved(ReviewWorkbenchFlow flow) {
        followedFile(flow.current(), shownFile).ifPresent(file -> {
            shownFile = file;
            submitWorkbenchState();
        });
    }

    /** The file the state's selection moves to (pure): {@code current}'s, when it is not {@code shown}. */
    static Optional<String> followedFile(Optional<FlowModel.Hunk> current, String shown) {
        return current.map(FlowModel.Hunk::file).filter(file -> !file.equals(shown));
    }

    /**
     * AC15 for a hunk diff (any thread): the file changed after the diff,
     * so the status shows the changed-since notice and one reload runs,
     * unless {@link MismatchMemo} has seen this exact mismatch reload
     * already (a file whose text can never match git's, which would reload
     * in a loop).
     */
    private void hunkChangedSince(ReviewScope current, String path, String left, String right) {
        ReviewTabRefresher reloads = refresher;
        if (reloads == null) {
            return;
        }
        changedSince(mismatchMemo, path, left, right, () -> {
            // The flag before the reload: the reload's synchronous LOADING report
            // must not erase the notice; only the fresh result's terminal state does.
            changedSincePending = true;
            onEdt(() -> renderStatus(ReviewTabStatus.LOADING, ReviewTabStatus.CHANGED_SINCE_MESSAGE));
        }, () -> reloads.reload(current));
    }

    /**
     * {@link #hunkChangedSince}'s order (pure over its arguments): the
     * notice first, then {@code reload} only when {@code memo} schedules one
     * for this mismatch.
     */
    static void changedSince(MismatchMemo memo, String path, String left, String right, Runnable notice,
                             Runnable reload) {
        notice.run();
        if (memo.schedulesReload(path, left, right)) {
            reload.run();
        }
    }

    /** The flow centre's side of the live review. */
    private final class FlowActions implements ReviewWorkbenchFlowView.Actions {

        /**
         * The hunk's diff, built off the EDT: the snapshot's row for
         * {@code path}, both sides' texts, and the git fragments, scrolled to
         * {@code scrollKey}. Empty when the texts no longer match the diff's
         * rows (the file changed since), which also reloads the review
         * ({@link #hunkChangedSince}).
         */
        @Override
        public CompletableFuture<Optional<ReviewDiffRequests.RequestContext>> hunkContext(String path, int hunkIndex,
                                                                                        String scrollKey) {
            ReviewScope current = scope;
            ReviewContents texts = contents;
            ReviewTabModel.Snapshot rows = snapshot;
            if (current == null || texts == null || rows == null || disposed.get()) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            try {
                return CompletableFuture.supplyAsync(() -> {
                    Optional<ReviewTabModel.FileRow> row = rows.files().stream()
                            .filter(candidate -> candidate.path().equals(path))
                            .findFirst();
                    if (row.isEmpty()) {
                        return Optional.<ReviewDiffRequests.RequestContext>empty();
                    }
                    UnifiedDiff.FileDiff file = row.get().diff();
                    String left = texts.leftText(current, file);
                    String right = texts.rightText(current, file);
                    if (!ReviewContents.matchesRows(left, file, false) || !ReviewContents.matchesRows(right, file, true)) {
                        hunkChangedSince(current, path, left, right);
                        return Optional.<ReviewDiffRequests.RequestContext>empty();
                    }
                    mismatchMemo.reset(); // fresh data matched: the next mismatch again means a change
                    // Only this hunk's fragments: the viewer then folds the file's other changes like
                    // unchanged code, and the card shows the change its section is about.
                    List<LineFragment> fragments = ReviewFragments.fragmentsFor(onlyHunk(file, hunkIndex), left, right);
                    Optional<Path> worktreeFile = worktreeFileOf(current, rootFor(current), file);
                    ReviewDiffContents.warm(worktreeFile);
                    var askSource = new ReviewDiffRequests.AskSource(current.diffRoot(), current.repoRoot(),
                            file.oldPath().orElse(file.path()), file.path(), conversion(file.path()));
                    return Optional.of(new ReviewDiffRequests.RequestContext(path, ReviewDiffRequests.plan(left,
                            right, fragments, ReviewDiffRequests.scrollTarget(scrollKey)), worktreeFile,
                            Optional.of(askSource)));
                }, plugin.executor());
            } catch (RejectedExecutionException e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        /**
         * The ask card's way into a review comment: converts an exchange's
         * answer into a human finding on the exchange's selection lines. EDT
         * entry, off-EDT completion.
         */
        private ReviewDiffRequests.AskSource.Conversion conversion(String path) {
            return (record, side, viewer, answer) -> {
                ReviewTabModel.Snapshot rows = snapshot;
                if (rows == null || scope == null || disposed.get()) {
                    return CompletableFuture.completedFuture(
                            ReviewDiffRequests.AskSource.Conversion.Result.refused(STILL_LOADING));
                }
                Optional<DiffSelection.Range> range = gitRange(rows, path, side, record.range());
                if (range.isEmpty()) {
                    return CompletableFuture.completedFuture(
                            ReviewDiffRequests.AskSource.Conversion.Result.refused(NO_RANGE));
                }
                ReviewDiffInlays layer = layers.stream().filter(candidate -> candidate.shows(viewer)).findFirst()
                        .orElse(null);
                if (layer == null) {
                    return CompletableFuture.completedFuture(
                            ReviewDiffRequests.AskSource.Conversion.Result.refused(NOT_SHOWN));
                }
                return openConversionComposer(layer, range.get(), answer);
            };
        }

        /**
         * The reviewer's comment on the hunk, stored as a human finding on
         * its changed lines ({@link #addComment}) in the lane {@code toPr}
         * names: the added lines, or the removed ones for a hunk that only
         * removes. Refused when the snapshot no longer lists the hunk.
         */
        @Override
        public CompletableFuture<Optional<String>> comment(FlowModel.Hunk hunk, String text, boolean toPr) {
            ReviewTabModel.Snapshot rows = snapshot;
            Optional<DiffSelection.Range> range = rows == null ? Optional.empty() : hunkRange(rows, hunk);
            return range.isEmpty()
                    ? CompletableFuture.completedFuture(Optional.of(FINDING_GONE_HUNK))
                    : addComment(range.get(), text, Severity.QUESTION, toPr)
                            .thenApply(message -> message.filter(shown -> !COMMENT_ADDED.equals(shown)));
        }

        @Override
        public CompletableFuture<Optional<String>> submitReview() {
            return openSubmit();
        }

        @Override
        public CompletableFuture<Optional<String>> sendToSession() {
            return ReviewTabProvider.this.sendToSession().thenApply(
                    message -> Optional.of(message.map(TriageCards.Surfaced::text).orElse(SEND_DELIVERED)));
        }

        /**
         * One approved verdict per digest, dated against a fresh diff
         * ({@link ReviewVerdictCommands#markHunks}) and settled in no tour
         * step: the flow walks the whole queue, not one section. Completes
         * with the command's refusal, empty when written.
         */
        @Override
        public CompletableFuture<Optional<String>> approve(List<String> digests) {
            ReviewScope current = scope;
            ReviewVerdictCommands verdicts = commands;
            if (current == null || verdicts == null) {
                return CompletableFuture.completedFuture(Optional.of(STILL_LOADING));
            }
            return verdicts.markHunks(current, digests, Optional.empty())
                    .thenApply(result -> result instanceof ReviewVerdictCommands.Result.Refused refused
                            ? Optional.of(refused.reason())
                            : Optional.<String>empty());
        }

        /**
         * A hunk's own decoration layer and gutter "+", as the file view's:
         * the file's finding cards, gutter marks and ranges, read off the EDT
         * now and on every store change, until {@code lifetime} ends. Of
         * reads that overlap, only the one started last is applied.
         */
        @Override
        public Consumer<FrameDiffTool.DiffViewer> decorator(String path, int hunkIndex, Disposable lifetime) {
            ReviewDiffInlays layer = new ReviewDiffInlays(ReviewDiffInlays.platformEdt(), labeledCards(
                    ReviewDiffInlays.triageCards(Clock.systemDefaultZone(), cardActions)));
            ReviewSymbolNavigation symbolNavigation = new ReviewSymbolNavigation();
            ReviewGutterComments gutter = new ReviewGutterComments(
                    target -> resolve(target).isPresent(),
                    target -> composeIn(layer, Optional.of(target)));
            layers.add(layer);
            AtomicBoolean ended = new AtomicBoolean();
            // Refreshes can finish out of order on the executor: only the latest one started applies.
            AtomicLong latest = new AtomicLong();
            Disposer.register(lifetime, () -> {
                ended.set(true);
                layers.remove(layer);
                layer.dispose();
            });
            Runnable refresh = () -> {
                long generation = latest.incrementAndGet();
                try {
                    plugin.executor().execute(() -> {
                        ReviewScope current = scope;
                        AnnotationStore annotations = store;
                        ReviewTabModel.Snapshot rows = snapshot;
                        if (current == null || annotations == null || rows == null || ended.get()) {
                            return;
                        }
                        rows.files().stream().filter(row -> row.path().equals(path)).findFirst().ifPresent(row -> {
                            ReviewDiffInlays.Decorations decorations = hunkDecorations(row, hunkIndex,
                                    annotations.forScope(current.id()));
                            onEdt(() -> {
                                if (!ended.get() && latest.get() == generation) {
                                    layer.setDecorations(decorations);
                                    consumePendingEdit(layer, decorations);
                                }
                            });
                        });
                    });
                } catch (RejectedExecutionException e) {
                    // The plugin is shutting down: the card goes with it.
                }
            };
            AnnotationStore annotations = store;
            if (annotations != null) {
                Runnable unsubscribe = annotations.addChangeListener(key -> refresh.run());
                Disposer.register(lifetime, unsubscribe::run);
            }
            refresh.run();
            return viewer -> {
                layer.viewerChanged(viewer);
                gutter.viewerChanged(viewer);
                symbolNavigation.viewerChanged(viewer);
            };
        }

        /** A card for a finding about the whole change, with the hunk cards' own write side. */
        @Override
        public Optional<JComponent> findingCard(ReviewAnnotation finding) {
            return Optional.of(labeledCards(ReviewDiffInlays.triageCards(Clock.systemDefaultZone(), cardActions))
                    .card(finding, Optional.empty()));
        }
    }

    /** What the flow says when a hunk to comment on is no longer in the review. */
    static final String FINDING_GONE_HUNK = "The hunk is gone: the review changed since it was shown.";

    /**
     * The changed lines of {@code hunk} in {@code rows} as one comment range
     * (pure): the new side over its added lines, or the old side over its
     * removed lines for a hunk that only removes. Empty when the snapshot no
     * longer lists the hunk.
     */
    static Optional<DiffSelection.Range> hunkRange(ReviewTabModel.Snapshot rows, FlowModel.Hunk hunk) {
        return rows.files().stream().filter(row -> row.path().equals(hunk.file())).findFirst()
                .filter(row -> hunk.index() < row.diff().hunks().size()
                        && hunk.index() < row.hunkDigests().size()
                        && row.hunkDigests().get(hunk.index()).equals(hunk.digest()))
                .flatMap(row -> {
                    UnifiedDiff.Hunk lines = row.diff().hunks().get(hunk.index());
                    boolean adds = lines.lines().stream().anyMatch(line -> line.kind() == UnifiedDiff.Line.Kind.ADD);
                    UnifiedDiff.Line.Kind kind = adds ? UnifiedDiff.Line.Kind.ADD : UnifiedDiff.Line.Kind.DEL;
                    int[] span = lines.lines().stream().filter(line -> line.kind() == kind)
                            .mapToInt(line -> (adds ? line.newLine() : line.oldLine()).orElse(0))
                            .filter(n -> n > 0).sorted().toArray();
                    return span.length == 0 ? Optional.empty() : DiffSelection.resolve(row.diff(),
                            adds ? DiffSelection.Side.NEW : DiffSelection.Side.OLD, span[0], span[span.length - 1]);
                });
    }

    /** What a selection with no reviewable range is told. */
    static final String NO_RANGE =
            "Select changed lines of the diff: a review comment goes on the lines the change touches.";
    /** What a comment asked for in a diff the review no longer shows is told. */
    static final String NOT_SHOWN = "This diff is no longer part of the review: refresh the review.";

    /**
     * Opens the comment composer for a diff selection (the selection
     * action), in the diff itself: under the last line of the selection,
     * resolved within one hunk of the file's diff, in the hunk diff that
     * shows {@code viewer}. Returns why no composer opened: the selection
     * has no reviewable range, or no live hunk diff shows the viewer; empty
     * when it opened. EDT.
     */
    static Optional<String> compose(Project project, FrameDiffTool.DiffViewer viewer,
                                    Optional<ReviewSelection.Target> target) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        if (provider == null || provider.disposed.get()) {
            return Optional.of(NOT_SHOWN);
        }
        return provider.layers.stream().filter(layer -> layer.shows(viewer)).findFirst()
                .map(layer -> provider.composeIn(layer, target))
                .orElse(Optional.of(NOT_SHOWN));
    }

    /**
     * Opens the composer for {@code target} in {@code layer}'s diff; its
     * buttons store the comment in the lane they name ({@link #addComment}),
     * after which the
     * store change draws it there as a finding card. Returns
     * {@link #NO_RANGE} when the target resolves to no range. EDT.
     */
    private Optional<String> composeIn(ReviewDiffInlays layer, Optional<ReviewSelection.Target> target) {
        Optional<DiffSelection.Range> resolved = target.flatMap(this::resolve);
        if (resolved.isEmpty()) {
            return Optional.of(NO_RANGE);
        }
        DiffSelection.Range range = resolved.get();
        ReviewScope current = scope;
        boolean pullRequestReview = current != null && current.pr().isPresent();
        ReviewCommentComposer composer = new ReviewCommentComposer(range, pullRequestReview,
                composerActions(layer, null, range));
        layer.openComposer(new ReviewDiffInlays.Composer(range.file(), range.endKey(), composer));
        composer.focusText();
        return Optional.empty();
    }

    /**
     * The composer's write side: a new comment stored at {@code range}, or —
     * when {@code key} is given — the comment {@code key} saved with the typed
     * text and severity, its lane unchanged. Both close on {@code layer}.
     */
    private ReviewCommentComposer.Actions composerActions(ReviewDiffInlays layer, ReviewAnnotation.Key key,
                                                          DiffSelection.Range range) {
        return new ReviewCommentComposer.Actions() {
            @Override
            public CompletableFuture<Optional<String>> submit(String text, Severity severity, boolean toPr) {
                return addComment(range, text, severity, toPr)
                        .thenApply(message -> message.filter(shown -> !COMMENT_ADDED.equals(shown)));
            }

            @Override
            public CompletableFuture<Optional<String>> update(String text, Severity severity) {
                return updateComment(key, text, severity);
            }

            @Override
            public void close() {
                layer.closeComposer();
            }
        };
    }

    /**
     * An ask exchange's selection as review line keys: the exchange's
     * 0-based document lines on {@code side} of {@code path} resolved within
     * its hunk of the snapshot's file diff. A selection whose first line is
     * no diff row has no range — the same rule a hand-written comment obeys,
     * because GitHub takes a comment only on lines the change touches. Pure.
     */
    static Optional<DiffSelection.Range> gitRange(ReviewTabModel.Snapshot rows, String path,
                                                  EditorAskDiffOrigin side, EditorAskRecord.TextRange range) {
        int first = range.startLine() + 1;
        // The end coordinates belong to endOffset, the exclusive end: a selection that
        // ends at a line start (endColumn 0) covers up to the line before it.
        int last = range.endColumn() == 0 && range.endLine() > range.startLine()
                ? range.endLine()
                : range.endLine() + 1;
        DiffSelection.Side which = side == EditorAskDiffOrigin.BASE ? DiffSelection.Side.OLD : DiffSelection.Side.NEW;
        return rows.files().stream().filter(row -> row.path().equals(path)).findFirst()
                .flatMap(row -> DiffSelection.resolve(row.diff(), which, first, last));
    }

    /**
     * Opens the comment composer for a converted ask's answer, prefilled, in
     * {@code layer}'s diff. The returned future reports the attempt's end:
     * stored (the composer saved the comment) or cancelled (closed without
     * saving). A refused submit is not an end — the composer shows its own
     * refusal and stays open for a retry — so the future stays pending and
     * the ask card keeps waiting. EDT.
     */
    private CompletableFuture<ReviewDiffRequests.AskSource.Conversion.Result> openConversionComposer(
            ReviewDiffInlays layer, DiffSelection.Range range, String prefill) {
        CompletableFuture<ReviewDiffRequests.AskSource.Conversion.Result> outcome = new CompletableFuture<>();
        ReviewScope current = scope;
        boolean pullRequestReview = current != null && current.pr().isPresent();
        ReviewCommentComposer composer = new ReviewCommentComposer(range, pullRequestReview,
                new ReviewCommentComposer.Actions() {
                    @Override
                    public CompletableFuture<Optional<String>> submit(String text, Severity severity, boolean toPr) {
                        return addComment(range, text, severity, toPr).thenApply(message -> {
                            Optional<String> filtered = message.filter(m -> !COMMENT_ADDED.equals(m));
                            if (filtered.isEmpty()) {
                                outcome.complete(ReviewDiffRequests.AskSource.Conversion.Result.stored());
                            }
                            return filtered;
                        });
                    }

                    @Override
                    public CompletableFuture<Optional<String>> update(String text, Severity severity) {
                        // A conversion composer writes a new comment; only an editing
                        // composer (opened with a Prefill) ever calls update.
                        return CompletableFuture.failedFuture(
                                new IllegalStateException("A conversion composer does not edit comments"));
                    }

                    @Override
                    public void close() {
                        layer.closeComposer();
                        // A stored submit completes the outcome before its close() runs, so this
                        // only ever reports a composer closed without saving.
                        outcome.complete(ReviewDiffRequests.AskSource.Conversion.Result.cancelled());
                    }
                });
        composer.text.setText(prefill);
        layer.openComposer(new ReviewDiffInlays.Composer(range.file(), range.endKey(), composer));
        composer.focusText();
        return outcome;
    }

    /** A selection target's range in the latest snapshot's file diff; empty when the file or the range is not there. */
    private Optional<DiffSelection.Range> resolve(ReviewSelection.Target target) {
        ReviewTabModel.Snapshot current = snapshot;
        if (current == null) {
            return Optional.empty();
        }
        return current.files().stream()
                .filter(row -> row.path().equals(target.path()))
                .findFirst()
                .flatMap(row -> DiffSelection.resolve(row.diff(), target.side(), target.first(), target.last()));
    }

    /**
     * Stores the reviewer's comment as a human finding at the range
     * ({@link #humanComment}), in the lane {@code toPr} names. Off the EDT,
     * on the plugin's executor.
     */
    private CompletableFuture<Optional<String>> addComment(DiffSelection.Range range, String text, Severity severity,
                                                           boolean toPr) {
        AnnotationStore annotations = store;
        ReviewScope current = scope;
        if (annotations == null || current == null) {
            return CompletableFuture.completedFuture(Optional.of(STILL_LOADING));
        }
        return CompletableFuture.supplyAsync(() -> {
            annotations.upsert(humanComment(current, range, text, severity, Instant.now(), toPr));
            return Optional.of(COMMENT_ADDED);
        }, plugin.executor());
    }

    /**
     * The reviewer's comment at {@code range} as a human finding (pure):
     * confirmed, and posted to the PR when the reviewer chose that lane
     * ({@code toPr}) in a pull request review, so it waits in the outbox's
     * PR lane there; otherwise it is an instruction for the session. A local
     * review has no PR lane, whatever {@code toPr} says.
     */
    static ReviewAnnotation humanComment(ReviewScope scope, DiffSelection.Range range, String text,
                                         Severity severity, Instant at, boolean toPr) {
        return ReviewAnnotation.human(scope.id(), range.file(), range.startKey(), range.endKey(),
                new ReviewAnnotation.Message("You", at, text), severity)
                .withPostToPr(toPr && scope.pr().isPresent());
    }

    /** {@link #addComment}'s answer once a comment is stored. */
    static final String COMMENT_ADDED = "Comment added to the Outbox.";
    /** What an edit says when it did not save: gone already, or no longer a draft. */
    static final String NOT_EDITED = "This comment was not saved: it no longer exists,"
            + " or it was already posted or sent to the session.";
    /** What a delete says when it did not delete: gone already, or no longer a draft. */
    static final String NOT_DELETED = "This comment was not deleted: it no longer exists,"
            + " or it was already posted or sent to the session.";

    /**
     * Saves an edit of the reviewer's own comment {@code key}: its first
     * message's text and severity are replaced, replies and lane kept.
     * Off the EDT, on the plugin's executor.
     */
    private CompletableFuture<Optional<String>> updateComment(ReviewAnnotation.Key key, String text,
                                                              Severity severity) {
        ReviewTriageActions actions = triage;
        if (actions == null) {
            return CompletableFuture.completedFuture(Optional.of(STILL_LOADING));
        }
        return actions.edit(key, text, severity)
                .thenApply(edited -> edited.isEmpty() ? Optional.of(NOT_EDITED) : Optional.<String>empty());
    }

    /** The edit waiting for its hunk's layer to decorate (EDT); null when no edit is pending. */
    private ReviewAnnotation pendingEdit;

    /**
     * The outbox's Edit on the reviewer's own draft comment: shows its hunk
     * and opens the composer there, pre-filled, its default button saving the
     * edit in the comment's lane. Empty when accepted; otherwise the refusal
     * to show. EDT. The gate and the prefill read the store, not the rendered
     * row (it can be arbitrarily stale); a hunk the snapshot no longer lists
     * is refused, never parked — a pending edit no layer ever decorates
     * silently drops the edit.
     */
    private Optional<String> editComment(ReviewAnnotation finding) {
        ReviewTabModel.Snapshot rows = snapshot;
        if (rows == null || scope == null) {
            return Optional.of(STILL_LOADING);
        }
        // An in-memory, synchronized read: no executor hop for one map lookup.
        AnnotationStore annotations = store;
        ReviewAnnotation stored = annotations == null ? null : annotations.byKey(finding.key()).orElse(null);
        if (stored == null || !ReviewTriageActions.deletable(stored)) {
            return Optional.of(NOT_EDITED);
        }
        boolean hunkListed = rows.files().stream().filter(row -> row.path().equals(stored.file()))
                .anyMatch(row -> homeHunk(row.diff(), stored.startKey()) >= 0);
        if (!hunkListed) {
            return Optional.of(FINDING_GONE_HUNK);
        }
        Optional<ReviewDiffInlays> showing = layers.stream()
                .filter(layer -> showsFinding(layer, stored))
                .findFirst();
        if (showing.isPresent()) {
            openEditComposer(showing.get(), stored);
            return Optional.empty();
        }
        pendingEdit = stored;
        showLine(stored.file(), stored.startKey());
        return Optional.empty();
    }

    /** Whether {@code layer}'s current decorations show the edited comment (pure). */
    private static boolean showsFinding(ReviewDiffInlays layer, ReviewAnnotation finding) {
        ReviewDiffInlays.Decorations shown = layer.decorations();
        return shown != null && shown.path().equals(finding.file())
                && shown.findings().stream().anyMatch(shownFinding -> shownFinding.key().equals(finding.key()));
    }

    /**
     * Opens the editing composer under the edited comment's last line in
     * {@code layer}'s diff; the store change rewrites its card and row.
     * {@code finding} passed {@link #editComment}'s
     * {@link ReviewTriageActions#deletable} gate, so its thread starts with
     * the comment's text. EDT.
     */
    private void openEditComposer(ReviewDiffInlays layer, ReviewAnnotation finding) {
        ReviewScope current = scope;
        boolean pullRequestReview = current != null && current.pr().isPresent();
        DiffSelection.Range range = new DiffSelection.Range(finding.file(), finding.startKey(), finding.endKey(),
                false);
        ReviewCommentComposer composer = new ReviewCommentComposer(range, pullRequestReview,
                new ReviewCommentComposer.Prefill(finding.thread().get(0).text(), finding.effectiveSeverity()),
                composerActions(layer, finding.key(), range));
        layer.openComposer(new ReviewDiffInlays.Composer(finding.file(), finding.endKey(), composer));
        composer.focusText();
    }

    /**
     * Shows the pending edit's composer when {@code decorations} — just applied to
     * {@code layer} — are the edited comment's hunk. Runs on every decoration
     * application, so it also catches a hunk pane built after the click. EDT.
     */
    private void consumePendingEdit(ReviewDiffInlays layer, ReviewDiffInlays.Decorations decorations) {
        if (pendingEdit != null && showsFinding(layer, pendingEdit)) {
            ReviewAnnotation pending = pendingEdit;
            pendingEdit = null;
            openEditComposer(layer, pending);
        }
    }

    /** The live review's checkout root and latest snapshot, for the review search scope. */
    record ReviewFiles(Path root, ReviewTabModel.Snapshot snapshot) {
    }

    /** The live review's files; empty before its first snapshot or without a live Review content. Any thread. */
    static Optional<ReviewFiles> reviewFiles(Project project) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        if (provider == null || provider.disposed.get()) {
            return Optional.empty();
        }
        ReviewScope scope = provider.scope;
        ReviewTabModel.Snapshot snapshot = provider.snapshot;
        return scope == null || snapshot == null
                ? Optional.empty()
                : Optional.of(new ReviewFiles(provider.rootFor(scope), snapshot));
    }

    /** Names the workbench tab after the review's subject ({@link #subjectOf}). EDT. */
    private void nameWorkbench(ReviewScope scope) {
        if (disposed.get() || project.isDisposed()) {
            return;
        }
        ReviewWorkbenchFile file = ReviewWorkbenchFile.of(project);
        file.setSubject(subjectOf(scope));
        FileEditorManagerEx.getInstanceEx(project).updateFilePresentation(file);
    }

    static void reloadFromChangesLink(Project project) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        if (provider == null) {
            SYS_LOG.log(Level.INFO, "The Changes link found no live review in "
                    + project.getName() + "; its own first load computes the diff");
            return;
        }
        provider.userReload();
    }

    /**
     * The reload half of the workbench's Refresh (EDT; {@link #regenerate}
     * is the other): a user-triggered load, so open documents
     * are saved first (Q9). Before a scope is resolved (still loading, or
     * the first load never completed) the whole load path re-runs, showing
     * its own placeholder and terminal state; nothing happens without a live
     * Review content. {@code done} runs on the EDT once the load reaches a
     * state other than LOADING, or at once when no load runs.
     */
    static void refresh(Project project, Runnable done) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        if (provider == null || provider.disposed.get()) {
            done.run();
            return;
        }
        provider.refreshesDone.add(done);
        if (provider.scope == null || provider.refresher == null) {
            ReviewDocumentSaves.saveOpenDocuments();
            provider.renderStatus(ReviewTabStatus.LOADING, ReviewTabStatus.LOADING.message());
            provider.submitLoad();
            return;
        }
        provider.userReload();
    }

    /**
     * The second half of the workbench's Refresh, once its reload ended
     * (EDT): asks the agent for the review the workbench holds again --
     * {@link #regenerated} says which -- and, at the moment that review is
     * handed to an agent, drops the findings it replaces
     * ({@link SupersededFindings}). The drop waits for the hand-off so a
     * cancelled model dialog, or a start that is refused, loses nothing.
     * The start shows its own progress and results. Nothing happens for a
     * remote review, before a scope is resolved, or when the workbench holds
     * no agent review to run again.
     */
    static void regenerate(Project project) {
        ReviewTabProvider provider = project.getUserData(LIVE_PROVIDER);
        String base = project.getBasePath();
        if (provider == null || provider.disposed.get() || base == null
                || ReviewTabOpener.remoteContext(project).isPresent()) {
            return;
        }
        ReviewScope scope = provider.scope;
        ReviewBackend backend = provider.plugin.reviewBackend().orElse(null);
        if (scope == null || backend == null) {
            return;
        }
        AnnotationStore findings = backend.annotationStore();
        regenerated(backend.tourStore().forScope(scope.id()).map(record -> record.tour().kind()),
                findings.forScope(scope.id()), WorktreeReview.sphinxAvailable(scope.repoRoot()))
                .ifPresent(start -> ReviewTabOpener.startReview(project, Path.of(base), scope, start,
                        ReviewIntent.Origin.WORKBENCH, () -> dropSuperseded(findings, scope.id(), start)));
    }

    /**
     * Which agent review a Refresh runs again (pure): the stored review's own
     * kind; with none stored, the Sphinx review when the checkout has Sphinx
     * findings and the harness can still run it. Empty when there is no
     * agent review to run again -- Refresh never starts a first one.
     */
    static Optional<ReviewTabOpener.ReviewStart> regenerated(Optional<ReviewTour.Kind> stored,
            List<ReviewAnnotation> findings, boolean sphinxAvailable) {
        if (stored.isPresent()) {
            return Optional.of(switch (stored.get()) {
                case TOUR -> ReviewTabOpener.ReviewStart.TOUR;
                case SECTIONS -> ReviewTabOpener.ReviewStart.SECTIONS;
            });
        }
        return sphinxAvailable && findings.stream().anyMatch(ReviewTabProvider::fromSphinx)
                ? Optional.of(ReviewTabOpener.ReviewStart.SPHINX)
                : Optional.empty();
    }

    /** Removes what a new run of {@code start} replaces: Sphinx's findings for its review, the others for Drydock's. */
    static void dropSuperseded(AnnotationStore findings, String scopeId, ReviewTabOpener.ReviewStart start) {
        SupersededFindings.of(findings.forScope(scopeId), start == ReviewTabOpener.ReviewStart.SPHINX)
                .forEach(findings::remove);
    }

    private static boolean fromSphinx(ReviewAnnotation finding) {
        return ReviewAnnotation.SPHINX_AUTHOR.equals(finding.author());
    }

    /** A user-triggered re-run (workbench Refresh, Changes link): save first (Q9, EDT), then reload. */
    private void userReload() {
        if (disposed.get()) {
            finishRefreshes();
            return;
        }
        ReviewDocumentSaves.saveOpenDocuments();
        ReviewScope scope = this.scope;
        ReviewTabRefresher refresher = this.refresher;
        if (scope == null || refresher == null) {
            finishRefreshes();
            return;
        }
        mismatchMemo.reset(); // manual Refresh always reloads, and a mismatch after it may again mean a change
        reloadFresh(scope);
    }

    /**
     * Re-resolves the scope's base (fresh PR read and throttled fetch included)
     * and reloads with it. The rebind lands in the registry -- same scope id,
     * base updated in place -- so the registry change listener adopts it into
     * {@code this.scope} for the reloads after this one. A failed refresh
     * reloads with the scope as it stands: the diff re-runs against the
     * previously resolved base, whose provenance the status already reports.
     *
     * <p>A burst of reloads (a file-save burst, an agent turn's edits) shares
     * one in-flight refresh per scope id inside {@link ReviewBaseRefresher},
     * and only the latest call's completion reloads -- so completions can
     * neither multiply the diff runs nor rebind the tab out of order.</p>
     */
    private void reloadFresh(ReviewScope scope) {
        ReviewTabRefresher reloads = this.refresher;
        if (reloads == null) {
            // Nothing can reload (not wired yet, or torn down): degrade to no
            // reload, but release any workbench Refresh waiting on one.
            onEdt(this::finishRefreshes);
            return;
        }
        long generation = baseRefreshGeneration.incrementAndGet();
        ReviewBaseRefresher refresher = this.baseRefresher;
        if (refresher == null) {
            reloads.reload(scope);
            return;
        }
        // The refresh runs before reload can report it: show the progress now,
        // so a slow base refresh still visibly does something (AGENTS: every
        // user-triggered async op shows progress immediately).
        onEdt(() -> refreshStatus(ReviewTabStatus.LOADING, ReviewTabStatus.LOADING.message()));
        refresher.refresh(scope).whenComplete((fresh, error) -> {
            ReviewTabRefresher target = this.refresher;
            if (target == null || disposed.get()) {
                return; // dispose already released the waiting Refreshes
            }
            if (generation != baseRefreshGeneration.get()) {
                // A later reload owns the tab's next load -- and the terminal
                // state that ends this one's progress. Reloading here could
                // only rebind out of order.
                return;
            }
            ReviewScope shown = this.scope;
            if (appliesBaseRefresh(scope, shown)) {
                target.reload(error == null && fresh != null ? fresh : shown);
            } else if (shown != null) {
                // The tab moved to another scope with no reload of its own
                // after this one: never switch back to the scope it left, but
                // still end the progress shown above with a load of what it shows.
                target.reload(shown);
            } else {
                onEdt(this::finishRefreshes);
            }
        });
    }

    /**
     * Whether a base refresh of {@code refreshed} may reload the tab: only
     * while the tab still shows that scope (by id -- the registry's adopted
     * copy of the same scope counts). A refresh completing after the user
     * moved on must not switch the tab back.
     */
    static boolean appliesBaseRefresh(ReviewScope refreshed, ReviewScope shown) {
        return refreshed != null && shown != null && shown.id().equals(refreshed.id());
    }

    // ---- helpers ------------------------------------------------------------

    private Path basePath() {
        String base = project.getBasePath();
        return base == null ? null : Path.of(base);
    }

    /**
     * The terminal state a scope-resolution failure maps to: not a git
     * checkout (outside a repository, not listed as a worktree, or an
     * unreadable path) for the checkout-shape failures; the diff-failed
     * state (which carries the cause's message) for anything else, logged
     * at WARNING by the caller.
     */
    private static ReviewTabStatus statusOf(Throwable failure) {
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                ? failure.getCause() : failure;
        if (cause instanceof NotAGitRepositoryException
                || cause instanceof IllegalStateException
                || cause instanceof UncheckedIOException
                || cause instanceof IOException) {
            return ReviewTabStatus.NOT_GIT;
        }
        return ReviewTabStatus.DIFF_FAILED;
    }

    /** Schedules {@link #load} on the plugin executor; a shutdown race is ignored, not thrown. */
    private void submitLoad() {
        try {
            plugin.executor().execute(this::load);
        } catch (RejectedExecutionException e) {
            SYS_LOG.log(Level.WARNING, "Review tab load not scheduled: plugin executor is shut down");
        }
    }

    private static void onEdt(Runnable runnable) {
        Application application = ApplicationManager.getApplication();
        if (application == null || application.isDispatchThread()) {
            runnable.run();
        } else {
            application.invokeLater(runnable);
        }
    }

    /** Closes a tab-owned service, isolated: one failure never skips the rest. */
    private static void closeQuietly(AutoCloseable service) {
        if (service == null) {
            return;
        }
        try {
            service.close();
        } catch (Exception e) {
            SYS_LOG.log(Level.WARNING, "Closing the review tab's "
                    + service.getClass().getSimpleName() + " failed", e);
        }
    }

    /**
     * The refresher's production scheduler: one daemon thread for the
     * debounce/coalesce windows, cancellable per task, shut down with the
     * tab. Never real time is slept here — that discipline is the fake
     * scheduler's, in the refresher's tests.
     */
    private static final class DebounceScheduler implements ReviewTabRefresher.Scheduler {

        private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "drydock-review-tab-refresh");
            thread.setDaemon(true);
            return thread;
        });

        @Override
        public ReviewTabRefresher.Cancelable schedule(Runnable task, long delayMs) {
            ScheduledFuture<?> future = scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        }

        void shutdown() {
            scheduler.shutdownNow();
        }
    }
}
