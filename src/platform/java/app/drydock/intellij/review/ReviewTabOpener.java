package app.drydock.intellij.review;

import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryId;
import app.drydock.git.GitStatusService;
import app.drydock.git.WorktreeService;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.tasks.WorktreeReview;
import app.drydock.review.ReviewIntent;
import app.drydock.review.ReviewScope;
import app.drydock.review.tour.ReviewTour;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.ui.Messages;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opens the review workbench — what the console strip's Changes link
 * does on both of its paths (AC18): in the session's own window
 * ({@code SessionCommandHandlers}) and in the hosted jump
 * ({@code AgentConsoles}' "Changes ↗", which first raises that window).
 *
 * <p><strong>Order.</strong> The Changes link is a user-triggered load
 * (Q9): open documents are saved first, on the EDT, before any background
 * work. The loading placeholder then appears at once, before any
 * background work: a visible "Loading review…" progress whose
 * body is the mint of the checkout's review scope, bound to {@code
 * linkSession} — the session whose Changes link opened the workbench (Q7,
 * T8). Only when that mint settles does the open path start the project's
 * live review ({@link ReviewService}). That ordering is what makes the
 * binding flow: the live review's own load resolves the same checkout
 * read-mostly, so by the time it runs the registry already holds the
 * link-bound scope and the provider hands it out unchanged instead of
 * minting unbound (AC19). Then the review workbench tab opens
 * ({@link ReviewWorkbenchFile#open}), and an already-loaded review
 * re-runs its diff (spec "Refresh": the Changes link re-runs the diff); a
 * review that was only just started is computing its first diff
 * already.</p>
 *
 * <p><strong>Threading.</strong> {@link #open} is called on the EDT; the
 * mint runs inside the visible progress task's background body, never on
 * the EDT and never in a tree builder; the host calls land on the EDT
 * through the task's own completion.</p>
 */
public final class ReviewTabOpener {

    private static final Logger LOG = System.getLogger(ReviewTabOpener.class.getName());

    /**
     * The open path's platform calls: the live review starts, the workbench
     * opens, and its diff re-runs.
     * Faked in tests.
     */
    interface Host {
        /**
         * Starts the project's live review ({@link ReviewService}), the one
         * the workbench shows; nothing when it is running already. EDT.
         */
        void startLiveReview(Project project);

        /** Q9: saves the open documents ({@link ReviewDocumentSaves#saveOpenDocuments}); EDT, write intent. */
        void saveDocuments(Project project);

        /** Re-runs the diff of the live content's scope ({@code ReviewTabProvider}); EDT, after the content exists. */
        void reloadTab(Project project);

        /**
         * Switches the live content to {@code scope} (already recorded, see {@link #requestedScope}) and
         * re-runs its diff; content created after the record adopts it on its first load. EDT.
         */
        void showScope(Project project, ReviewScope scope);

        /**
         * Opens the review workbench tab ({@link ReviewWorkbenchFile}) over the
         * live content; EDT, after the activation created that content.
         */
        void openWorkbench(Project project);
    }

    /**
     * The scope source the open path mints through: {@link
     * ReviewTabScopes#resolve}, whose mint is bound to {@code linkSession}
     * (Q7) and never rebinds a scope the registry already holds (AC19).
     * Faked in tests.
     */
    interface ScopeSource {
        CompletableFuture<ReviewScope> resolve(Path checkout, Optional<ManagedAgentSession> linkSession);
    }

    /**
     * The open path's loading state (AC18): shows {@code text} at once,
     * runs {@code background} off the EDT, then {@code done} on the EDT.
     * One seam because in production they are one thing — a visible
     * progress task whose body is the background work — so the placeholder
     * cannot appear after the work has already started. In tests the fake
     * records the placeholder and then drives the two halves.
     */
    interface Loading {
        void run(Project project, String text, Runnable background, Runnable done);
    }

    private static final ReviewTabOpener PRODUCTION = new ReviewTabOpener(
            new ProductionHost(), ReviewTabOpener::mintScope, new ProgressLoading(), new PreparationOffers());

    private final Host host;
    private final ScopeSource scopes;
    private final Loading loading;
    private final Preparation preparations;

    ReviewTabOpener(Host host, ScopeSource scopes, Loading loading, Preparation preparations) {
        this.host = Objects.requireNonNull(host, "host");
        this.scopes = Objects.requireNonNull(scopes, "scopes");
        this.loading = Objects.requireNonNull(loading, "loading");
        this.preparations = Objects.requireNonNull(preparations, "preparations");
    }

    /**
     * Opens the Review tab in {@code project}'s window — the session's own
     * window on both strip paths, because that is what each caller passes.
     * EDT.
     *
     * <p>{@code linkSession} is the session whose Changes link opened the
     * tab; the mint is bound to it (Q7), so that agent's {@code review_*}
     * calls reach the scope the tab shows. An empty link (a direct open of
     * the workbench) mints unbound.</p>
     */
    public static void open(Project project, Optional<ManagedAgentSession> linkSession) {
        PRODUCTION.openIn(project, linkSession);
    }

    /**
     * As {@link #open} with no link session, without the empty-review
     * preparation offer: for a checkout opened to be reviewed by hand, where
     * the workbench's Review menu asks for an agent review. EDT.
     */
    public static void openWithoutOffer(Project project) {
        openWithoutOffer(project, Optional.empty());
    }

    /**
     * As {@link #open}, without the empty-review preparation offer: for the
     * Review tab of a review session just started, whose agent is preparing
     * the review the offer would ask for. EDT.
     */
    public static void openWithoutOffer(Project project, Optional<ManagedAgentSession> linkSession) {
        PRODUCTION.openIn(project, linkSession, false);
    }

    /**
     * As {@link #openWithoutOffer(Project, Optional)}, showing {@code scope} when present: the exact
     * scope a review session was started on, which the workbench switches to even when it already
     * shows another scope of the same checkout. EDT.
     */
    public static void openWithoutOffer(Project project, Optional<ManagedAgentSession> linkSession,
                                        Optional<ReviewScope> scope) {
        if (scope.isPresent()) {
            PRODUCTION.openScopeIn(project, scope.get());
        } else {
            openWithoutOffer(project, linkSession);
        }
    }

    /** The project user-data key carrying the scope a review start asked the workbench to show. */
    private static final Key<ReviewScope> REQUESTED_SCOPE = Key.create("drydock.review.requestedScope");

    /** The scope a review start asked {@code project}'s workbench to show, if any; never consumed. */
    static Optional<ReviewScope> requestedScope(Project project) {
        synchronized (project) {
            return Optional.ofNullable(project.getUserData(REQUESTED_SCOPE));
        }
    }

    /**
     * The explicit-scope open: the scope is already minted and bound to its session, so there is no
     * mint and no offer. It is recorded before the content can be created, so a new provider's first
     * load and a live provider's switch show the same scope.
     */
    void openScopeIn(Project project, ReviewScope scope) {
        Objects.requireNonNull(project, "project");
        Objects.requireNonNull(scope, "scope");
        if (project.isDisposed()) {
            return;
        }
        Optional<RemoteContext> remote = remoteContext(project);
        if (remote.isPresent()) {
            openRemoteIn(project, remote.get());
            return;
        }
        host.saveDocuments(project);
        synchronized (project) {
            project.putUserData(REQUESTED_SCOPE, scope);
        }
        host.startLiveReview(project);
        host.openWorkbench(project);
        host.showScope(project, scope);
    }

    /**
     * Opens Review focused on one finding (AC5's gutter navigation): the
     * target is recorded <em>before</em> anything the open path does, so
     * it works even when the dedicated window's content has never been
     * created — activation creates the content lazily (T7's factory), and
     * the recorded target is already waiting wherever that content's
     * first snapshot lands (T9 consumes it). EDT.
     *
     * <p>The gutter click carries no link session, so its mint is unbound
     * — the same scope a direct open of the workbench mints. A malformed
     * target (null/blank path or id) records nothing: the window still
     * opens, the selection simply never changes.</p>
     */
    public static void openFinding(Project project, String file, String findingId) {
        PRODUCTION.openFindingIn(project, file, findingId);
    }

    private static final Key<RemoteContext> REMOTE_CONTEXT = Key.create("drydock.review.remoteContext");

    /**
     * The typed workbench context of a remote session: which session and the safe label shown
     * ("Remote workspace box · target"); never a path, endpoint or token. The hosting window is the
     * registered project's own local one, so this, not the base path, says what the workbench shows.
     */
    public record RemoteContext(ManagedSessionId session, String label) {
        public RemoteContext {
            Objects.requireNonNull(session, "session");
            Objects.requireNonNull(label, "label");
        }
    }

    /**
     * Reveals the remote session's workbench: reveal-only — it records the context and shows the
     * workbench, never invokes, enrolls or submits, and needs no attached console. EDT.
     */
    public static void openRemote(Project project, RemoteContext context) {
        PRODUCTION.openRemoteIn(project, context);
    }

    /** The project's remote workbench context, if the workbench shows a remote session. */
    public static Optional<RemoteContext> remoteContext(Project project) {
        synchronized (project) {
            return Optional.ofNullable(project.getUserData(REMOTE_CONTEXT));
        }
    }

    /** Returns the workbench to local scope (the next open takes the local path). */
    public static void clearRemoteContext(Project project) {
        synchronized (project) {
            project.putUserData(REMOTE_CONTEXT, null);
        }
    }

    /**
     * The remote branch: before document saves, scope minting, checkout paths and the local
     * diff re-run. No fake local checkout is resolved or opened.
     */
    void openRemoteIn(Project project, RemoteContext context) {
        Objects.requireNonNull(project, "project");
        Objects.requireNonNull(context, "context");
        if (project.isDisposed()) {
            return;
        }
        synchronized (project) {
            project.putUserData(REMOTE_CONTEXT, context);
        }
        host.startLiveReview(project);
        host.openWorkbench(project);
    }

    /** The open path over the seams; see {@link #open}. */
    void openIn(Project project, Optional<ManagedAgentSession> linkSession) {
        openIn(project, linkSession, true);
    }

    /** As {@link #openIn(Project, Optional)}; {@code offer} false skips the preparation offer. */
    void openIn(Project project, Optional<ManagedAgentSession> linkSession, boolean offer) {
        Objects.requireNonNull(project, "project");
        Objects.requireNonNull(linkSession, "linkSession");
        if (project.isDisposed()) {
            return;
        }
        Optional<RemoteContext> remote = remoteContext(project);
        if (remote.isPresent()) {
            openRemoteIn(project, remote.get()); // reveal only: no save, mint or local checkout
            return;
        }
        // Q9: a user-triggered load saves open documents first, on the EDT,
        // before the background work the placeholder fronts.
        // (The save itself takes the write-intent lock: ReviewDocumentSaves.)
        host.saveDocuments(project);
        // The placeholder next (AC18): the click visibly does something
        // before any background work starts, and before the window's
        // content is created. The mint hands its outcome to the EDT half through the
        // reference — one open, one hand-off; two opens racing is the same
        // accepted race the mint documents, and each finish reads only its
        // own outcome.
        AtomicReference<Outcome> minted = new AtomicReference<>();
        loading.run(project, ReviewTabStatus.LOADING.message(),
                () -> mint(project, linkSession, minted),
                () -> finish(project, minted.get(), offer));
    }

    /** The gutter path over the seams; see {@link #openFinding}. */
    void openFindingIn(Project project, String file, String findingId) {
        Objects.requireNonNull(project, "project");
        if (project.isDisposed()) {
            return;
        }
        // Before activation — the whole point of the seam: the content the
        // activation may create consumes the target from the project, so
        // the target must be recorded first, from the click, with no
        // content in sight.
        FindingTarget.of(file, findingId).ifPresent(target -> recordPendingFinding(project, target));
        openIn(project, Optional.empty());
    }

    /**
     * The background half: the mint of the window's checkout scope, bound
     * to the link session (T8, Q7), plus the data probe that decides the
     * empty-review offer. The minted value itself is the tab's to read —
     * this path only establishes it in the registry. The probe runs here,
     * off the EDT, because it reads the persisted stores.
     */
    private void mint(Project project, Optional<ManagedAgentSession> linkSession, AtomicReference<Outcome> into) {
        Path checkout = reviewedCheckout(project, linkSession);
        try {
            ReviewScope scope = scopes.resolve(checkout, linkSession).join();
            boolean foreign = !sameDirectory(checkout, checkoutOf(project));
            into.set(new Outcome(scope, checkout, foreign, preparations.hasData(scope)));
        } catch (RuntimeException e) {
            // The open is not lost: the tab's own load resolves the same
            // checkout and shows the failure in its own states (AC22).
            // What this loses is only this link's binding — the same
            // accepted race ReviewTabScopes documents for two loads of one
            // checkout.
            LOG.log(Level.WARNING,
                    "The Changes link could not bind the Review tab's scope for " + checkout, rootCause(e));
        }
    }

    /**
     * The EDT half after the mint: the live review and the workbench, then
     * its diff re-run. When the minted scope carries no review data (no findings, no
     * tour — a checkout no review was ever prepared for), the open ends in
     * the preparation offer instead of a silently empty window: the review
     * data lives with the checkout a review ran against, and a session that
     * never had one must be told so, with the launch one confirmation away.
     */
    private void finish(Project project, Outcome outcome, boolean offer) {
        if (project.isDisposed()) {
            return;
        }
        if (outcome != null && outcome.foreign()) {
            // A session in another checkout than this window's (a worktree review session whose console
            // is a tab in the main window): show exactly the scope its agent posts into. Recorded before
            // the content can be created, as the explicit open does, so the load adopts it.
            synchronized (project) {
                project.putUserData(REQUESTED_SCOPE, outcome.scope());
            }
            host.startLiveReview(project);
            host.openWorkbench(project);
            host.showScope(project, outcome.scope());
        } else {
            selectTab(project);
        }
        if (!offer || outcome == null || outcome.hasData()) {
            return; // not offered here, mint failed (already warned), or a review exists for this checkout
        }
        if (preparations.offer(project, outcome.checkout(), outcome.scope())) {
            preparations.launch(project, outcome.checkout(), outcome.scope());
        }
    }

    /**
     * The EDT half: the live review, the workbench, then the diff re-run.
     */
    private void selectTab(Project project) {
        if (project.isDisposed()) {
            return;
        }
        host.startLiveReview(project);
        host.openWorkbench(project);
        host.reloadTab(project);
    }

    /**
     * The mint's outcome handed from the background half to the EDT half:
     * the scope (never null here — a failed mint stores nothing) and whether
     * it already carries review data. The flag is computed off the EDT,
     * where the stores are read.
     */
    private record Outcome(ReviewScope scope, Path checkout, boolean foreign, boolean hasData) { }

    /** Whether two paths are one directory: by real path, else normalized. File I/O: never on the EDT. */
    static boolean sameDirectory(Path a, Path b) {
        try {
            return a.toRealPath().equals(b.toRealPath());
        } catch (IOException | RuntimeException e) {
            return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
        }
    }

    /**
     * The empty-review offer's seams: the data probe (off the EDT, reading
     * the persisted stores), the question (EDT), and the launch (EDT;
     * resolves the main root and branch itself). Faked in tests.
     */
    interface Preparation {

        /**
         * Whether {@code scope} already carries review data — at least one
         * finding or a tour. In-memory store reads; called off the EDT.
         */
        boolean hasData(ReviewScope scope);

        /**
         * Asks whether to run the review preparation for {@code scope}'s
         * checkout; true on acceptance, false on dismissal. EDT.
         */
        boolean offer(Project project, Path checkout, ReviewScope scope);

        /**
         * Launches the review-preparation flow (the task window's Review
         * flow) for {@code scope}'s checkout. EDT; the checkout's main root
         * and branch are resolved on a background thread, never here.
         */
        void launch(Project project, Path checkout, ReviewScope scope);
    }

    /**
     * The checkout a Changes-link open reviews (pure but for the window's base path): the linked
     * local session's own working directory, else the window's. A session's console is often a tab in
     * another checkout's window (the main window hosting a worktree's review session), and its agent's
     * {@code review_*} calls post into the scope of the checkout it runs in, so the window's base path
     * would mint a scope the agent never writes to.
     */
    static Path reviewedCheckout(Project project, Optional<ManagedAgentSession> linkSession) {
        return linkSession.filter(session -> session.workspaceBox().isEmpty())
                .map(ManagedAgentSession::workingDirectory)
                .orElseGet(() -> checkoutOf(project));
    }

    /** The window's own checkout: its base path. */
    private static Path checkoutOf(Project project) {
        String base = project.getBasePath();
        if (base == null) {
            throw new IllegalStateException(project + " has no base path");
        }
        return Path.of(base);
    }

    // ---- the pending gutter-navigation target (AC5, the T8 seam) ----------

    /** The project user-data key carrying the pending finding target. */
    private static final Key<FindingTarget> PENDING_FINDING = Key.create("drydock.review.pendingFinding");

    /**
     * Records the pending target on the project — the seam between the
     * gutter click and the window's content. The target must live on the
     * project, not the content: the click can run before any content
     * exists, and the content T7's factory creates lazily on activation
     * finds the target already recorded. Project-scoped user data, never
     * a global a test could replace; deterministic on every path — a
     * later record overwrites, a take clears, project disposal discards.
     *
     * <p><strong>Threading.</strong> The record, the peek and the take are
     * atomic against each other: each runs inside a critical section
     * synchronized on the project itself — a per-project monitor, never
     * a global lock — because 263's {@code Project} extends only
     * {@code UserDataHolder}, whose platform's atomic put-if-absent
     * ({@code putUserDataIfAbsent}) lives one level down on
     * {@code UserDataHolderEx} and is not statically callable on a
     * project. The critical sections hold only the two user-data calls
     * and nothing else, so nothing else can be locked inside them; the
     * EDT is the natural caller of all three (the gutter click records
     * there, the content's rebuild completion takes there), but the
     * contract holds from any thread.</p>
     */
    static void recordPendingFinding(Project project, FindingTarget target) {
        Objects.requireNonNull(project, "project");
        Objects.requireNonNull(target, "target");
        synchronized (project) {
            project.putUserData(PENDING_FINDING, target);
        }
    }

    /**
     * The recorded target without consuming it — the peek a consumer can
     * check first. Atomic against the record and the take: the same
     * per-project critical section as its siblings.
     */
    static Optional<FindingTarget> pendingFinding(Project project) {
        Objects.requireNonNull(project, "project");
        synchronized (project) {
            return Optional.ofNullable(project.getUserData(PENDING_FINDING));
        }
    }

    /**
     * Takes the recorded target, clearing it: exactly one consumer gets
     * it, exactly once — whichever take runs first wins and every later
     * take finds nothing. The get and the clear are one critical section,
     * so two concurrent consumers can never both walk away with the
     * target.
     */
    static Optional<FindingTarget> takePendingFinding(Project project) {
        Objects.requireNonNull(project, "project");
        synchronized (project) {
            FindingTarget target = project.getUserData(PENDING_FINDING);
            if (target != null) {
                project.putUserData(PENDING_FINDING, null);
            }
            return Optional.ofNullable(target);
        }
    }

    /**
     * A gutter-navigation target (AC5): the finding's stable file path
     * and finding id — the value keys the tree's rows carry
     * ({@code ReviewTabModel.FileRow#path()},
     * {@code ReviewTabModel.FindingRow#id()}), so a snapshot rebuild
     * cannot invalidate a recorded target the way object identity would.
     */
    record FindingTarget(String filePath, String findingId) {

        FindingTarget {
            Objects.requireNonNull(filePath, "filePath");
            Objects.requireNonNull(findingId, "findingId");
            if (filePath.isBlank() || findingId.isBlank()) {
                throw new IllegalArgumentException(
                        "A finding target needs a file path and a finding id: '" + filePath + "'/'" + findingId + "'");
            }
        }

        /**
         * The target from caller input, or empty when the input is
         * malformed (null/blank path or id) — a malformed target is
         * simply never recorded, never an exception out of a click.
         */
        static Optional<FindingTarget> of(String filePath, String findingId) {
            if (filePath == null || filePath.isBlank() || findingId == null || findingId.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new FindingTarget(filePath, findingId));
        }
    }

    /** The project user-data key carrying the pending file target. */
    private static final Key<FileTarget> PENDING_FILE = Key.create("drydock.review.pendingFile");

    /**
     * Opens Review on {@code file} at {@code scrollKey} (a source editor's
     * "Back to review"): the target is recorded before the open, as
     * {@link #openFinding} records its finding, so the content's first
     * snapshot or the workbench navigator finds it waiting. A malformed
     * target records nothing; the window still opens. EDT.
     */
    public static void openFile(Project project, String file, String scrollKey) {
        Objects.requireNonNull(project, "project");
        if (project.isDisposed()) {
            return;
        }
        if (file != null && !file.isBlank() && scrollKey != null && !scrollKey.isBlank()) {
            synchronized (project) {
                project.putUserData(PENDING_FILE, new FileTarget(file, scrollKey));
            }
        }
        PRODUCTION.openIn(project, Optional.empty(), false);
    }

    /** Takes the recorded file target, clearing it: one consumer, once (the finding target's rule). */
    static Optional<FileTarget> takePendingFile(Project project) {
        Objects.requireNonNull(project, "project");
        synchronized (project) {
            FileTarget target = project.getUserData(PENDING_FILE);
            if (target != null) {
                project.putUserData(PENDING_FILE, null);
            }
            return Optional.ofNullable(target);
        }
    }

    /** A "Back to review" target: the file's diff path and the line key to scroll to. */
    record FileTarget(String filePath, String scrollKey) {
        FileTarget {
            Objects.requireNonNull(filePath, "filePath");
            Objects.requireNonNull(scrollKey, "scrollKey");
        }
    }

    /**
     * The production scope source: {@link ReviewTabScopes} over the
     * backend's own registry, through git services this mint owns (the
     * backend exposes no accessors for them) and closes once the mint
     * settles. It waits for the plugin's initialization, so a link that
     * beats it still mints bound instead of losing the binding to the
     * tab's later unbound mint.
     */
    private static CompletableFuture<ReviewScope> mintScope(Path checkout,
                                                             Optional<ManagedAgentSession> linkSession) {
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        return plugin.initialization().thenCompose(ignored -> {
            ReviewBackend backend = plugin.reviewBackend().orElse(null);
            if (backend == null) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("The Drydock review service did not start"));
            }
            WorktreeService worktrees = new WorktreeService();
            GitStatusService git = new GitStatusService();
            ReviewTabScopes scopes = new ReviewTabScopes(worktrees, git, backend.scopeRegistry(),
                    () -> ReviewTabVisibility.sessions(plugin));
            return scopes.resolve(checkout, linkSession).whenComplete((scope, error) -> {
                closeQuietly(worktrees, "worktree service");
                closeQuietly(git, "git service");
            });
        });
    }

    /** The cause behind a future's wrapper, never the wrapper itself. */
    private static Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** Closes a mint-owned service, isolated: one failure never skips the rest. */
    private static void closeQuietly(AutoCloseable service, String name) {
        try {
            service.close();
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Closing the Changes link's " + name + " failed", e);
        }
    }

    // ---- the review intent carried through the workbench (INV-20) -----------

    /** The project user-data key carrying the explicit review intent a workbench was opened with. */
    private static final Key<ReviewIntent> RECORDED_INTENT = Key.create("drydock.review.intent");

    /**
     * Records the explicit intent a workbench window was opened with (a PR row's PR), on the
     * project, before the open. A later record replaces it.
     */
    public static void recordIntent(Project project, ReviewIntent intent) {
        Objects.requireNonNull(project, "project");
        Objects.requireNonNull(intent, "intent");
        synchronized (project) {
            project.putUserData(RECORDED_INTENT, intent);
        }
    }

    /** The intent recorded on {@code project}, if any; never consumed. */
    static Optional<ReviewIntent> recordedIntent(Project project) {
        Objects.requireNonNull(project, "project");
        synchronized (project) {
            return Optional.ofNullable(project.getUserData(RECORDED_INTENT));
        }
    }

    /**
     * The intent a review start carries. A recorded intent for the same checkout is the explicit
     * context and names what is reviewed (with the kind this start asks for); anything else — no
     * context, or context recorded for another checkout — is explicit local changes. The scope's
     * PR metadata and the branch name are deliberately not inputs. Throws when there is neither a
     * recorded intent nor a registered repository to name.
     *
     * <p>{@code origin} is the gesture that started this review, and the intent carries it even
     * over recorded context: a workbench Run in a PR row's window must stay a workbench Run, or
     * {@link WorktreeReview} only focuses the review session already running there instead of
     * sending it the new review. The one exception is a recorded {@code PULL_REQUEST_URL}, kept
     * because the launch re-verifies the URL's pull request from that origin; the workbench's Run
     * of such a review is told apart by {@link WorktreeReview#asWorkbenchRun} instead.</p>
     */
    static ReviewIntent resolveIntent(Optional<ReviewIntent> recorded, Path checkout, ReviewStart start,
                                      ReviewIntent.Origin origin,
                                      Supplier<Optional<RepositoryId>> registeredRepository) {
        ReviewTour.Kind kind = start == ReviewStart.SECTIONS ? ReviewTour.Kind.SECTIONS : ReviewTour.Kind.TOUR;
        Optional<ReviewIntent> explicit = recorded.filter(intent ->
                intent.checkout() instanceof ReviewIntent.Local local && samePath(local.path(), checkout));
        if (explicit.isPresent()) {
            ReviewIntent intent = explicit.get();
            ReviewIntent.Origin carried = intent.origin() == ReviewIntent.Origin.PULL_REQUEST_URL
                    ? intent.origin() : origin;
            return new ReviewIntent(intent.repository(), intent.checkout(), intent.session(), intent.target(),
                    carried, kind);
        }
        RepositoryId repository = registeredRepository.get().orElseThrow(() -> new IllegalStateException(
                "The repository of " + checkout + " is not registered with Drydock, so its review has no target."));
        return ReviewIntent.local(repository, new ReviewIntent.Local(checkout), Optional.empty(), origin, kind);
    }

    /** The production host calls: the live review started, the workbench opened, the diff re-run. */
    private static final class ProductionHost implements Host {

        @Override
        public void startLiveReview(Project project) {
            ReviewService.ensureStarted(project);
        }

        @Override
        public void saveDocuments(Project project) {
            ReviewDocumentSaves.saveOpenDocuments();
        }

        @Override
        public void reloadTab(Project project) {
            ReviewTabProvider.reloadFromChangesLink(project);
        }

        @Override
        public void showScope(Project project, ReviewScope scope) {
            ReviewTabProvider.showRequestedScope(project, scope);
        }

        @Override
        public void openWorkbench(Project project) {
            ReviewWorkbenchFile.open(project);
        }
    }

    /**
     * The production loading state: a backgroundable progress task — the
     * placeholder the click shows at once, whose body is the mint and
     * whose completion (on the EDT) opens the tab (AC18). The mint
     * therefore never runs on the EDT.
     */
    private static final class ProgressLoading implements Loading {

        @Override
        public void run(Project project, String text, Runnable background, Runnable done) {
            ProgressManager.getInstance().run(new Task.Backgroundable(project, text, true) {
                @Override
                public void run(@NotNull ProgressIndicator indicator) {
                    indicator.setIndeterminate(true);
                    background.run();
                }

                @Override
                public void onFinished() {
                    done.run();
                }
            });
        }
    }

    /**
     * The production empty-review offer. The probe reads the review
     * backend's persisted stores (findings, tours) — in-memory maps loaded
     * when the backend started, so the read never blocks on disk. The
     * offer is a plain ok/cancel dialog; the launch reuses the task
     * window's Review flow ({@link WorktreeReview#reviewWithModelDialog}),
     * which owns its own background work, model pickers and in-flight
     * guard — this class only finds the checkout's main root and branch
     * for it, off the EDT.
     */
    private static final class PreparationOffers implements Preparation {

        @Override
        public boolean hasData(ReviewScope scope) {
            return DrydockPluginService.getInstance().reviewBackend()
                    .map(backend -> !backend.annotationStore().forScope(scope.id()).isEmpty()
                            || backend.tourStore().forScope(scope.id()).isPresent())
                    // No backend: the mint failed before any store existed —
                    // never offer a launch that cannot start.
                    .orElse(true);
        }

        @Override
        public boolean offer(Project project, Path checkout, ReviewScope scope) {
            if (project.isDisposed()) {
                return false;
            }
            return Messages.showOkCancelDialog(project,
                    "No review has been prepared for " + checkout.getFileName() + ".\n\n"
                            + "Run the review preparation? An agent reviews this checkout and "
                            + "produces the findings and tour the review board shows.",
                    "Drydock Review",
                    "Run preparation", "Cancel", AllIcons.General.QuestionDialog) == Messages.OK;
        }

        @Override
        public void launch(Project project, Path checkout, ReviewScope scope) {
            startReview(project, checkout, scope, ReviewStart.TOUR);
        }
    }

    /** Which agent review the workbench asks for. */
    enum ReviewStart {
        /** The section-based review: the change grouped into sections, no checks. */
        SECTIONS,
        /** The educational tour, with its checks. */
        TOUR,
        /** The harness's sphinx review. */
        SPHINX
    }

    /**
     * Starts a review session on {@code scope}'s checkout through the task
     * window's Review flow: the section-based review or the educational tour,
     * each with its model dialog ({@link WorktreeReview#reviewWithModelDialog}),
     * or the harness's sphinx review ({@link WorktreeReview#reviewSphinx}). That flow owns its background work, pickers and
     * in-flight guard; this finds the checkout's main root and branch for
     * it, off the EDT. EDT.
     */
    static void startReview(Project project, Path checkout, ReviewScope scope, ReviewStart start) {
        startReview(project, checkout, scope, start, ReviewIntent.Origin.LOCAL_TREE);
    }

    /**
     * As {@link #startReview(Project, Path, ReviewScope, ReviewStart)}; {@code origin} is the
     * gesture that started the review ({@link #resolveIntent}). The intent is resolved here, from
     * the context recorded for this checkout ({@link #recordIntent}) and the registered
     * repository, never from the scope's PR metadata or the branch name. EDT.
     */
    static void startReview(Project project, Path checkout, ReviewScope scope, ReviewStart start,
                            ReviewIntent.Origin origin) {
        startReview(project, checkout, scope, start, origin, () -> { });
    }

    /**
     * As {@link #startReview(Project, Path, ReviewScope, ReviewStart, ReviewIntent.Origin)};
     * {@code handOff} runs once the review is handed to an agent, and not for one that ends
     * before that ({@link WorktreeReview#onHandOff}). EDT.
     */
    static void startReview(Project project, Path checkout, ReviewScope scope, ReviewStart start,
                            ReviewIntent.Origin origin, Runnable handOff) {
        if (project.isDisposed() || remoteContext(project).isPresent()) {
            return; // a remote scope has no local checkout to review
        }
        ReviewIntent intent;
        try {
            intent = resolveIntent(recordedIntent(project), checkout, start, origin, () ->
                    DrydockPluginService.getInstance().sharedProjects().byRoot(scope.repoRoot())
                            .map(registered -> registered.id()));
        } catch (IllegalStateException e) {
            LOG.log(Level.WARNING, "No review intent for " + checkout, e);
            Messages.showErrorDialog(project, e.getMessage(), "Drydock Review");
            return;
        }
        startReview(project, checkout, scope, start, intent, origin == ReviewIntent.Origin.WORKBENCH, handOff);
    }

    /**
     * Starts the review for {@code intent}. The task window's Review flow
     * ({@link WorktreeReview}) is handed the intent, so its origin decides whether an existing
     * session is re-invoked (workbench Run) or only joined, never the incidental PR metadata.
     */
    static void startReview(Project project, Path checkout, ReviewScope scope, ReviewStart start,
                            ReviewIntent intent) {
        startReview(project, checkout, scope, start, intent, intent.origin() == ReviewIntent.Origin.WORKBENCH,
                () -> { });
    }

    /**
     * As {@link #startReview(Project, Path, ReviewScope, ReviewStart, ReviewIntent)}, with the hand-off hook;
     * {@code workbenchRun} says the workbench asked, even when the intent keeps a URL review's origin
     * ({@link WorktreeReview#asWorkbenchRun}).
     */
    static void startReview(Project project, Path checkout, ReviewScope scope, ReviewStart start,
                            ReviewIntent intent, boolean workbenchRun, Runnable handOff) {
        Objects.requireNonNull(intent, "intent");
        Objects.requireNonNull(handOff, "handOff");
        if (remoteContext(project).isPresent()) {
            return;
        }
        LOG.log(Level.DEBUG, () -> "Starting " + start + " review for " + checkout + " with " + intent.target()
                + " from " + intent.origin());
        Path target = scope.diffRoot();
        WorktreeService worktrees = new WorktreeService();
        worktrees.list(checkout)
                .thenApply(listed -> {
                    WorktreeService.Worktree main = listed.stream()
                            .filter(WorktreeService.Worktree::mainCheckout).findFirst()
                            .orElseThrow(() -> new IllegalStateException(
                                    checkout + " is not in a git repository"));
                    WorktreeService.Worktree own = listed.stream()
                            .filter(entry -> samePath(entry.path(), target)).findFirst()
                            .orElse(main);
                    // The task window's own branch fallback: a detached
                    // worktree is labelled by its directory name.
                    String branch = own.branch().orElse(String.valueOf(own.path().getFileName()));
                    return new String[] { main.path().toString(), own.path().toString(), branch };
                })
                .whenComplete((ignored, error) -> closeQuietly(worktrees, "worktree service"))
                .thenAccept(rootAndBranch -> ApplicationManager.getApplication().invokeLater(() -> {
                    if (project.isDisposed()) {
                        return;
                    }
                    Path mainRoot = Path.of(rootAndBranch[0]);
                    Path worktree = Path.of(rootAndBranch[1]);
                    WorktreeReview review = new WorktreeReview().onHandOff(handOff).asWorkbenchRun(workbenchRun);
                    switch (start) {
                        case SECTIONS, TOUR -> review.reviewWithModelDialog(project, mainRoot, worktree,
                                rootAndBranch[2], intent);
                        case SPHINX -> review.reviewSphinx(project, mainRoot, worktree, rootAndBranch[2], intent);
                    }
                }, ModalityState.nonModal()))
                .exceptionally(error -> {
                    LOG.log(Level.WARNING, "Could not resolve the checkout for the review of " + target,
                            rootCause(error));
                    return null;
                });
    }

    /** Real-path equality: macOS lists temporary directories as {@code /private/var/…}. */
    private static boolean samePath(Path a, Path b) {
        try {
            return a.toRealPath().equals(b.toRealPath());
        } catch (RuntimeException | IOException e) {
            return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
        }
    }
}
