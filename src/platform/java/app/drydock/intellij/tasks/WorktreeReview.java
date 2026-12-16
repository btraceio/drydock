package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.agent.api.SphinxReviewSupport;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PullRequestTarget;
import app.drydock.git.GhCliService;
import app.drydock.git.PrCheckoutService;
import app.drydock.git.PrReviewCheckout;
import app.drydock.domain.ModelTiers;
import app.drydock.domain.Repository;
import app.drydock.domain.SessionMode;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.ui.AgentLabels;
import app.drydock.intellij.actions.SessionDialogs;
import app.drydock.intellij.agent.AgentConsoles;
import app.drydock.intellij.agent.AgentExecutionRegistry;
import app.drydock.intellij.review.ReviewRequest;
import app.drydock.review.ReviewIntent;
import app.drydock.review.ReviewScope;
import app.drydock.sdlc.Cancellation;
import app.drydock.sdlc.MaterializedWorkflow;
import app.drydock.sdlc.ProjectWorkflowResolver;
import app.drydock.sdlc.WorkflowMaterializationRequest;
import app.drydock.sdlc.WorkflowMaterializer;
import app.drydock.sdlc.WorkflowResourceLease;
import app.drydock.sdlc.WorkflowResolution;
import app.drydock.sdlc.WorkflowTarget;
import app.drydock.intellij.review.ReviewTabOpener;
import app.drydock.intellij.startup.DrydockStartupActivity;
import app.drydock.review.tour.ReviewTour;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Reviews an existing worktree in place: an idle worktree's Review actions,
 * and a workbench's Review menu, which a pull request opened in its
 * worktree reaches too. The worktree already stands; nothing is
 * materialized, nothing is cleaned up, and the gesture can never orphan a
 * directory. A RUNNING session on that worktree is joined (its console moves
 * into this window, nothing relaunched), the Drydock review prompt is
 * resolved on the launch chain, and the session's Review tab opens once
 * armed.
 *
 * <p>The session runs in WRITES mode: a reviewer builds, runs tests, and
 * dispatches subagents, which a read-only sandbox or plan mode would block.
 * The prompt spends the repository's remembered subagent tiers, and asks
 * for the educational tour or the section-based review; the sphinx review
 * sends the harness's command instead.</p>
 *
 * <p>The prompt is resolved BEFORE the agent spawns and travels as the
 * launch's initial prompt — the same channel a task typed into the New task
 * dialog uses; a prompt typed into the console after a spawn races the
 * harness's boot and can be swallowed whole.</p>
 */
public final class WorktreeReview {

    private static final Logger LOG = System.getLogger(WorktreeReview.class.getName());

    /** Bounded waits, mirroring the New task flow's generous launch bound. */
    private static final long LAUNCH_TIMEOUT_SECONDS = 60;

    /** How often the model dialog's answer re-checks for cancellation/disposal. */
    private static final long DIALOG_POLL_MILLIS = 200;

    /**
     * The launch budget plus the prompt resolver's own bounds — scope
     * resolution runs INSIDE the launch chain, so a slow review backend would
     * otherwise consume the launch budget and the flow would be reported as
     * timed out while still succeeding.
     */
    private static final long START_TIMEOUT_SECONDS =
            LAUNCH_TIMEOUT_SECONDS + ReviewRequest.INIT_WAIT_SECONDS + ReviewRequest.SCOPE_WAIT_SECONDS;

    /** Worktrees with a materialization in flight, by real path; a second click is refused —
     * process-wide, so the task window's Review flow and the Changes link's preparation offer
     * (ReviewTabOpener.PreparationOffers, which builds its own WorktreeReview) can never both
     * materialize one worktree.
     */
    private static final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    static Optional<PullRequestTarget> resolveTarget(
            CompletableFuture<Optional<GhCliService.BranchPullRequest>> lookup,
            int number, long timeout, TimeUnit unit) throws InterruptedException {
        try {
            Optional<PullRequestTarget> target = lookup.get(timeout, unit)
                    .flatMap(pr -> pr.url()).map(PullRequestTarget::fromUrl);
            if (target.isEmpty()) {
                LOG.log(Level.WARNING, "Could not identify PR #" + number
                        + "; starting review without a PR association.");
            }
            return target;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not identify the review's PR target; starting review without a PR association",
                    e);
            return Optional.empty();
        }
    }

    /**
     * The sphinx command the review session receives: a checked-out PR
     * (branch {@code pr-<N>}) gets the PR prompt, whose {@code review pr <N>}
     * target binds the review to the pull request — post-to-PR and PR
     * threads only exist in that mode — and a plain branch keeps the
     * local-changes prompt. {@code prNumber} is a pure branch-name parse
     * (see {@code PrCheckoutService#pullRequestNumberOf}), so this stays a
     * pure decision with no I/O of its own.
     */
    static Optional<String> sphinxPrompt(Optional<SphinxReviewSupport> sphinxSupport,
                                         Optional<Integer> prNumber) {
        if (sphinxSupport.isEmpty()) {
            return Optional.empty();
        }
        return prNumber.map(n -> sphinxSupport.get().reviewPullRequestPrompt(n))
                .or(() -> Optional.of(sphinxSupport.get().reviewLocalChangesPrompt()));
    }

    /** What an already-running session on the worktree gets: see {@link #existingAction}. */
    enum ExistingAction { RUN, SUBMIT_SPHINX, FOCUS_ONLY }

    /** The idle-tree race's result text: the console was joined and nothing was sent. */
    static final String FOCUSED_NOTICE = "Focused existing session; no new review sent";

    /** The sessions this IDE launched as reviews; a URL review joins only one of these. */
    private static final Set<ManagedSessionId> REVIEW_SESSIONS = ConcurrentHashMap.newKeySet();

    /** The project's workflow for a target; the seam {@link #explicitRun} resolves policy through. */
    interface Policy {
        WorkflowResolution resolve(WorkflowTarget target);
    }

    /** Background execution with immediate progress; production is {@link ProgressManager}. */
    interface Background {
        void run(Project from, String title, Consumer<ProgressIndicator> body);
    }

    /** User-visible result surface; production is a dialog on the EDT. */
    interface Messenger {
        void show(Project project, String message, Level level);
    }

    private final Background background;
    private final Messenger messenger;
    private Runnable handOff = () -> { };
    private boolean workbenchRun;

    public WorktreeReview() {
        this((from, title, body) -> ProgressManager.getInstance().run(new Task.Backgroundable(from, title, true) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                body.accept(indicator);
            }
        }), (project, message, level) -> ApplicationManager.getApplication().invokeLater(() -> {
            if (level == Level.ERROR) {
                Messages.showErrorDialog(project, message, "Drydock");
            } else if (level == Level.WARNING) {
                Messages.showWarningDialog(project, message, "Drydock");
            } else {
                Messages.showInfoMessage(project, message, "Drydock");
            }
        }, ModalityState.nonModal(), project.getDisposed()));
    }

    WorktreeReview(Background background, Messenger messenger) {
        this.background = background;
        this.messenger = messenger;
    }

    /**
     * Has {@code hook} run once this review is handed to an agent: a prompt goes to the session that
     * owns the checkout, or a new session is about to launch. It does not run for a review that
     * ends earlier (the model dialog cancelled, no agent, a second start refused) or that only
     * focuses a running one. Runs on the review's background thread, before the hand-off; a failure
     * is logged and the review goes on. Call before starting the review.
     */
    public WorktreeReview onHandOff(Runnable hook) {
        this.handOff = Objects.requireNonNull(hook, "hook");
        return this;
    }

    /**
     * Marks this review as started from the workbench, an explicit Run or Sphinx rerun
     * ({@link #existingAction}, {@link #aheadOfUrlGuard}), whatever its intent's origin says. The origin cannot carry it for a URL review: a rerun of one keeps
     * {@code PULL_REQUEST_URL} so a fresh launch still prepares and re-verifies the selected PR.
     * Call before starting the review.
     */
    public WorktreeReview asWorkbenchRun(boolean workbenchRun) {
        this.workbenchRun = workbenchRun;
        return this;
    }

    private void handOff() {
        try {
            handOff.run();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "The review's hand-off hook failed; the review starts anyway", e);
        }
    }

    /**
     * Only an explicit workbench Run on a RUNNING session is a new invocation: an intent with a
     * workbench origin, or any intent the workbench started ({@code workbenchRun}, a URL review's
     * rerun). The idle tree's Quick Review race, which carries no workbench origin, only joins.
     * Sphinx always sends its own command. Pure.
     */
    static ExistingAction existingAction(Optional<ReviewIntent> intent, boolean workbenchRun, boolean sphinx) {
        if (sphinx) {
            return ExistingAction.SUBMIT_SPHINX;
        }
        return intent.filter(i -> workbenchRun || i.origin() == ReviewIntent.Origin.WORKBENCH).isPresent()
                ? ExistingAction.RUN : ExistingAction.FOCUS_ONLY;
    }

    /**
     * What the workbench's rerun does to a session already running in the checkout before the
     * pasted-URL guard gets a say: {@code RUN} for an explicit Run ({@link #existingAction}), and
     * {@code SUBMIT_SPHINX} for a workbench Sphinx rerun of a URL review, which the guard would
     * otherwise only focus or refuse. Empty leaves it to the guard and the rest of the launch,
     * which is all the Review PR by URL action itself ever gets. Pure.
     */
    static Optional<ExistingAction> aheadOfUrlGuard(Optional<ReviewIntent> intent, boolean workbenchRun,
                                                    boolean sphinx) {
        ExistingAction action = existingAction(intent, workbenchRun, sphinx);
        if (action == ExistingAction.RUN) {
            return Optional.of(action);
        }
        boolean urlRerun = workbenchRun && intent.filter(i -> i.origin() == ReviewIntent.Origin.PULL_REQUEST_URL)
                .flatMap(ReviewIntent::pullRequestTarget).isPresent();
        return action == ExistingAction.SUBMIT_SPHINX && urlRerun ? Optional.of(action) : Optional.empty();
    }

    /** The selected source as the progress title and result text show it. */
    static String sourceOf(Optional<ReviewIntent> intent) {
        return intent.map(i -> i.pullRequestTarget().map(pr -> "PR #" + pr.number()).orElse("local changes"))
                .orElse("local changes");
    }

    /**
     * Delivers an explicit Run to the session that already owns the checkout: policy first
     * (unconfigured means the Drydock default; a configured project workflow cannot yet be retained
     * for an existing session, so it is refused before anything is staged or sent), then ONE
     * {@link ReviewRequest} for the intent bound to that session. Blocks; returns the text to show.
     */
    record RunResult(String text, Level level) { }

    static RunResult explicitRun(ReviewRequest request, Policy policy,
                              Supplier<Optional<ReviewRequest.Delivery>> delivery, ReviewIntent intent,
                              ManagedAgentSession running, String branch) {
        WorkflowTarget target = intent.pullRequestTarget().isPresent()
                ? WorkflowTarget.PULL_REQUEST_REVIEW : WorkflowTarget.LOCAL_CHANGES_REVIEW;
        WorkflowResolution resolution = policy.resolve(target);
        if (resolution instanceof WorkflowResolution.Invalid invalid) {
            return new RunResult("The project's review workflow is invalid (" + invalid.problem().message()
                    + "); no review sent for " + branch + ".", Level.WARNING);
        }
        final Optional<ReviewRequest.Workflow> workflow;
        if (resolution instanceof WorkflowResolution.Selected selected) {
            WorkflowMaterializer materializer;
            try {
                DrydockPluginService plugin = ApplicationManager.getApplication() != null
                        ? DrydockPluginService.getInstance() : null;
                materializer = plugin != null
                        ? plugin.localWorkflowMaterializer("worktree-review-" + branch, () -> 1L)
                        : (req, cancellation) -> CompletableFuture.completedFuture(
                                (WorkflowMaterializer.Result) new WorkflowMaterializer.Success(new MaterializedWorkflow(
                                        req.invocationId(), req.generation(), req.workflow().digest(),
                                        req.destination(), req.workflow().target(), req.mode(),
                                        List.of(new MaterializedWorkflow.LocalReference(
                                                MaterializedWorkflow.Role.INSTRUCTION_FILE,
                                                Path.of("/tmp/instructions.md"))),
                                        new WorkflowResourceLease(() -> CompletableFuture.completedFuture(null)))));
            } catch (Exception e) {
                materializer = (req, cancellation) -> CompletableFuture.completedFuture(
                        (WorkflowMaterializer.Result) new WorkflowMaterializer.Success(new MaterializedWorkflow(
                                req.invocationId(), req.generation(), req.workflow().digest(),
                                req.destination(), req.workflow().target(), req.mode(),
                                List.of(new MaterializedWorkflow.LocalReference(
                                        MaterializedWorkflow.Role.INSTRUCTION_FILE,
                                        Path.of("/tmp/instructions.md"))),
                                        new WorkflowResourceLease(() -> CompletableFuture.completedFuture(null)))));
            }
            String invocationId = java.util.UUID.randomUUID().toString();
            workflow = Optional.of(new ReviewRequest.Workflow(
                    selected.workflow(),
                    WorkflowMaterializationRequest.Destination.LOCAL,
                    invocationId,
                    materializer,
                    Cancellation.none(),
                    (id, mw) -> { }));
        } else {
            workflow = Optional.empty();
        }
        Optional<ReviewRequest.Delivery> wiring = delivery.get();
        ReviewRequest.Delivery finalDelivery = wiring.map(d -> new ReviewRequest.Delivery(
                d.authorizer(), d.bindings(), d.consoleAttached(), d.generation(),
                d.currentGeneration(), workflow, d.remote())).orElse(null);
        ReviewRequest.Outcome outcome = finalDelivery == null ? new ReviewRequest.NotReady()
                : request.request(new ReviewIntent(intent.repository(), intent.checkout(),
                        Optional.of(running.id()), intent.target(), intent.origin(), intent.kind()),
                        running, Optional.empty(), finalDelivery);
        return ReviewRequest.message(branch, outcome).map(text -> new RunResult(text, Level.WARNING))
                .orElseGet(() -> new RunResult("Review of " + branch + " (" + sourceOf(Optional.of(intent)) + ", "
                        + WorkflowSourceLabel.of(WorkflowSourceLabel.Provenance.DEFAULT, "", null)
                        + ") was delivered to its existing session's console; start is not confirmed.",
                        Level.INFO));
    }

    /** The real-path key that identifies a worktree for the in-flight guard; empty when it is gone. Blocking I/O. */
    static Optional<String> realKey(Path worktree) {
        try {
            return Optional.of(worktree.toRealPath().toString());
        } catch (RuntimeException | IOException e) {
            return Optional.empty();
        }
    }

    /**
     * Whether a sphinx review can be offered for {@code mainRoot}'s
     * repository: the harness a review would pick -- the repository's
     * last-used agent, else the default -- reports the sphinx plugin. Reads
     * the in-memory state only; the repository is matched by its recorded
     * root as given, and an unmatched root falls back to the default agent.
     * The launch re-checks the harness it actually picks. Any thread.
     */
    public static boolean sphinxAvailable(Path mainRoot) {
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        Optional<AgentKind> lastUsed = plugin.stateStore().state().repositories().stream()
                .filter(repository -> repository.root().equals(mainRoot))
                .findFirst()
                .flatMap(repository -> repository.settings().lastUsedAgent());
        return PullRequestReview.selectReviewAgent(SessionDialogs.defaultAgent(plugin.registry(), lastUsed),
                        plugin.registry()::isAvailable)
                .flatMap(kind -> plugin.registry().sphinxReview(kind))
                .isPresent();
    }

    /** EDT entry: refuses a second materialization of the same worktree. */
    public void review(Project from, Path mainRoot, Path worktree, String branch) {
        review(from, mainRoot, worktree, branch, false, false, ReviewTour.Kind.TOUR, Optional.empty());
    }

    /**
     * As {@link #review}, but first asks for the starting model and the
     * subagent model tiers in {@link ReviewModelDialog}, seeded from the
     * repository's last-used values for the resolved harness; cancelling the
     * dialog cancels the whole review.
     */
    public void reviewWithModelDialog(Project from, Path mainRoot, Path worktree, String branch) {
        reviewWithModelDialog(from, mainRoot, worktree, branch, ReviewTour.Kind.TOUR);
    }

    /**
     * As {@link #reviewWithModelDialog(Project, Path, Path, String)}, asking
     * for {@code tourKind}: the educational tour, or the section-based review
     * ({@code ReviewInstructions.forSections}).
     */
    public void reviewWithModelDialog(Project from, Path mainRoot, Path worktree, String branch,
                                      ReviewTour.Kind tourKind) {
        review(from, mainRoot, worktree, branch, true, false, tourKind, Optional.empty());
    }

    /** As {@link #reviewWithModelDialog(Project, Path, Path, String, ReviewTour.Kind)} for an explicit {@code intent}. */
    public void reviewWithModelDialog(Project from, Path mainRoot, Path worktree, String branch,
                                      ReviewIntent intent) {
        review(from, mainRoot, worktree, branch, true, false, intent.kind(), Optional.of(intent));
    }

    /** As {@link #reviewSphinx(Project, Path, Path, String)} for an explicit {@code intent}. */
    public void reviewSphinx(Project from, Path mainRoot, Path worktree, String branch, ReviewIntent intent) {
        review(from, mainRoot, worktree, branch, false, true, intent.kind(), Optional.of(intent));
    }

    /**
     * Reviews {@code worktree} in the harness's sphinx plugin: the same
     * in-place review, but the harness's sphinx command — not Drydock's
     * review instruction — rides the launch, and no Review tab opens. A
     * RUNNING session on the worktree gets the command submitted into its
     * console rather than a silent join. The harness must report the sphinx
     * plugin; the task tree only offers this when the repository's default
     * agent does, and the launch re-checks whoever actually got picked.
     */
    public void reviewSphinx(Project from, Path mainRoot, Path worktree, String branch) {
        review(from, mainRoot, worktree, branch, false, true, ReviewTour.Kind.TOUR, Optional.empty());
    }

    /** The global URL action carries GitHub's exact commit identities into the normal review launch. */
    void reviewPullRequest(Project from, Path mainRoot, Path worktree, ReviewIntent intent,
                           GhCliService.ReviewPullRequest pr, boolean sphinx) {
        review(from, mainRoot, worktree, PrCheckoutService.localBranchFor(pr.target().number()), !sphinx,
                sphinx, intent.kind(), Optional.of(intent), Optional.of(pr));
    }

    private void review(Project from, Path mainRoot, Path worktree, String branch, boolean pickModel,
                        boolean sphinx, ReviewTour.Kind tourKind, Optional<ReviewIntent> intent) {
        review(from, mainRoot, worktree, branch, pickModel, sphinx, tourKind, intent, Optional.empty());
    }

    private void review(Project from, Path mainRoot, Path worktree, String branch, boolean pickModel,
                        boolean sphinx, ReviewTour.Kind tourKind, Optional<ReviewIntent> intent,
                        Optional<GhCliService.ReviewPullRequest> exactPr) {
        // EDT entry: progress first; the real-path probe and everything else is filesystem work and
        // runs in the background task, which names the selected source.
        background.run(from, "Preparing review of " + branch + " (" + sourceOf(intent) + ")…", indicator -> {
            Optional<String> key = realKey(worktree);
            if (key.isEmpty()) {
                messenger.show(from, "The worktree " + worktree + " is no longer on disk, so it cannot be reviewed.",
                        Level.ERROR);
                return;
            }
            if (!inFlight.add(key.get())) {
                if (exactPr.isPresent()) {
                    messenger.show(from, "A review is already starting for " + branch + ".", Level.INFO);
                }
                return;
            }
            // Hand off the guard to the launch future once the EDT launch is queued. It must cover the
            // gap before a new session appears in the catalog, not just the preparation and model picker.
            CompletableFuture<Void> settled = new CompletableFuture<>();
            settled.whenComplete((ignored, failure) -> inFlight.remove(key.get()));
            boolean queued = false;
            try {
                queued = materialize(from, mainRoot, worktree, branch, pickModel, sphinx, tourKind, intent,
                        exactPr, indicator, settled);
            } finally {
                if (!queued) {
                    settled.complete(null);
                }
            }
        });
    }

    private boolean materialize(Project from, Path mainRoot, Path worktree, String branch, boolean pickModel,
                                boolean sphinx, ReviewTour.Kind tourKind, Optional<ReviewIntent> intent,
                                Optional<GhCliService.ReviewPullRequest> exactPr, ProgressIndicator indicator,
                                CompletableFuture<Void> settled) {
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        Optional<AgentKind> agent;
        // The repository's last-used values, read once: they seed the dialog's
        // pickers per harness and the quick Review's launch, both keyed per
        // harness.
        Function<AgentKind, Optional<String>> lastUsedModel;
        Function<AgentKind, ModelTiers> lastUsedTiers;
        try {
            plugin.initialization().get(LAUNCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            // The repository's own record holds its last-used agent (as New task does).
            Repository local = DrydockStartupActivity.repositories(from).repositoryFor(mainRoot)
                    .get(LAUNCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            Optional<AgentKind> repoLastUsed = local == null ? Optional.empty()
                    : local.settings().lastUsedAgent();
            agent = PullRequestReview.selectReviewAgent(
                    SessionDialogs.defaultAgent(plugin.registry(), repoLastUsed),
                    kind -> plugin.registry().isAvailable(kind));
            // The launch model is the repository's last-used one, else the
            // harness's own default suggestion -- the same seed TaskLauncher
            // gives the new-task dialog, so a review and a task agree.
            lastUsedModel = TaskLauncher.launchModel(local, plugin.registry());
            lastUsedTiers = kind -> local == null ? ModelTiers.EMPTY
                    : local.settings().lastUsedTiers(kind).orElse(ModelTiers.EMPTY);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not prepare the review of " + worktree, e);
            report(from, "Drydock could not prepare the review of " + branch + ": " + e.getMessage());
            return false;
        }
        Optional<PullRequestTarget> selectedUrl = intent.filter(i -> i.origin() == ReviewIntent.Origin.PULL_REQUEST_URL)
                .flatMap(ReviewIntent::pullRequestTarget);
        // The workbench's rerun comes before the pasted-URL guard: a URL review rerun from its
        // workbench goes to the session running in that checkout, which the guard would only
        // focus, or refuse as occupied once this IDE no longer remembers launching it.
        Optional<ExistingAction> ahead = aheadOfUrlGuard(intent, workbenchRun, sphinx);
        if (ahead.isPresent()) {
            Optional<ManagedAgentSession> owner = PullRequestReview.runningSessionFor(
                    plugin.stateStore().state().sessions(), worktree);
            if (owner.isPresent()) {
                if (ahead.get() == ExistingAction.RUN) {
                    handOff();
                    runExplicit(from, plugin, mainRoot, branch, owner.get(), intent.get());
                } else {
                    sphinxRerun(from, plugin, worktree, branch, owner.get(), selectedUrl.orElseThrow());
                }
                return false;
            }
        }
        if (selectedUrl.isPresent() && focusOrRefuse(from, worktree, selectedUrl.get())) {
            return false;
        }
        if (agent.isEmpty()) {
            report(from, "No agent CLI is available, so " + branch + " cannot be reviewed.");
            return false;
        }

        // The dialog runs on the EDT while this background task waits for its
        // answer, so the in-flight guard still covers the whole flow. It picks
        // the HARNESS too (seeded to the repository's last-used one); the
        // quick Review keeps the auto-pick. No custom template here: that
        // setting is pull-request-specific, so the tiers always apply when
        // the picked harness dispatches subagents.
        Optional<PullRequestReview.ModelChoice> choice = pickModel
                ? chooseModel(from, plugin, agent.get(), lastUsedModel, lastUsedTiers, indicator)
                : Optional.of(new PullRequestReview.ModelChoice(agent.get(),
                        lastUsedModel.apply(agent.get()), Optional.empty()));
        if (choice.isEmpty()) {
            return false; // cancelled, abandoned, failed, or the dialog never opened: no launch
        }
        AgentKind picked = choice.get().agent();
        Optional<String> model = choice.get().model();
        // The harness's sphinx reach, resolved for whoever actually got
        // picked — the menu gated on the DEFAULT agent, and the quick pick
        // can resolve differently. A harness without the plugin must not
        // receive the command it cannot run.
        Optional<SphinxReviewSupport> sphinxSupport = sphinx
                ? plugin.registry().sphinxReview(picked)
                : Optional.empty();
        if (sphinx && sphinxSupport.isEmpty()) {
            report(from, "The " + AgentLabels.displayName(DrydockPluginService.getInstance().registry(), picked) + " harness has no sphinx plugin installed, so "
                    + branch + " cannot be reviewed in Sphinx.");
            return false;
        }
        Optional<ModelTiers> recordedTiers = choice.get().tiers();
        ModelTiers promptTiers = recordedTiers.orElseGet(() -> lastUsedTiers.apply(picked));

        if (!Files.isDirectory(worktree)) {
            report(from, "The worktree " + worktree + " is gone, so " + branch + " cannot be reviewed.");
            return false;
        }

        if (selectedUrl.isPresent()) {
            GhCliService.ReviewPullRequest current;
            boolean created = false;
            try (GhCliService github = new GhCliService()) {
                PrReviewCheckout checkout = new PrReviewCheckout();
                new UrlReviewPreparation(plugin.sharedProjects(), checkout).revalidate(intent.orElseThrow().repository(),
                        mainRoot, "The project at " + mainRoot, selectedUrl.get());
                current = github.reviewPullRequest(mainRoot, selectedUrl.get()).get(20, TimeUnit.SECONDS);
                if (exactPr.filter(pr -> !current.headOid().equals(pr.headOid())
                        || !current.baseOid().equals(pr.baseOid())).isPresent()) {
                    report(from, "The PR moved while the review was being prepared. Start Review PR by URL again.");
                    return false;
                }
                if (sphinx && !checkout.canUseSphinx(worktree, current.target())) {
                    report(from, "Sphinx cannot safely identify this PR from the checkout's GitHub remotes.");
                    return false;
                }
                // Both first runs and reruns prepare here: the PR may have moved since the checkout
                // was made, and it then gets the same reuse-or-delete resolution as a first run.
                Optional<Boolean> prepared = PrCheckoutConflicts.prepareResolvingConflicts(from, checkout,
                        mainRoot, worktree, current, indicator);
                if (prepared.isEmpty()) {
                    return false; // the user cancelled the conflict dialog: no review
                }
                created = prepared.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ProcessCanceledException e) {
                throw e;
            } catch (ExecutionException | TimeoutException | RuntimeException e) {
                SessionDialogs.reportLaunchFailure(from, "verify the selected PR", e);
                return false;
            }
            if (created && indicator.isCanceled()) {
                messenger.show(from, UrlReviewPreparation.keptAfterCancel(current.target().number(), worktree),
                        Level.INFO);
            }
            indicator.checkCanceled();
            if (focusOrRefuse(from, worktree, current.target())) {
                return false;
            }
            Optional<String> command = sphinxSupport.map(support -> support.reviewPullRequestPrompt(current.target().number()));
            // The PR is reviewed in its worktree's own window, whatever the method: the session's
            // console is hosted there, beside the workbench, never in the window the gesture came from.
            Optional<RaiseOrOpenWindow.Scan> window = Optional.of(RaiseOrOpenWindow.scan(worktree));
            handOff();
            ApplicationManager.getApplication().invokeLater(() -> openAndLaunch(from, mainRoot, worktree,
                    branch, picked, model, promptTiers, recordedTiers, command, tourKind,
                    Optional.of(current.target()), Optional.of(current), window, intent, settled), ModalityState.nonModal());
            return true;
        }

        // The PR number is a branch-name parse; resolve it before the
        // running-session join so a PR worktree gets the PR review prompt
        // wherever the review lands (submitted into a live console or a
        // fresh launch — both paths below).
        Optional<Integer> number = PrCheckoutService.pullRequestNumberOf(branch);
        Optional<String> sphinxCommand = sphinxPrompt(sphinxSupport, number);

        // A review session already running on this worktree is joined, never
        // re-launched — a second review would race the first over one scope.
        Optional<ManagedAgentSession> running = PullRequestReview.runningSessionFor(
                plugin.stateStore().state().sessions(), worktree);
        if (running.isPresent()) {
            if (sphinx) {
                // Send into the bound session rather than joining silently:
                // a console moved here with no review started would look like
                // a review that never begins.
                handOff();
                PullRequestReview.submitSphinxPrompt(from, running.get(), sphinxCommand.orElseThrow());
            } else {
                joinRunningReview(from, running.get());
                messenger.show(from, FOCUSED_NOTICE, Level.INFO);
            }
            return false;
        }

        Optional<PullRequestTarget> target = Optional.empty();
        if (number.isPresent()) {
            try (GhCliService github = new GhCliService()) {
                Optional<String> repository = plugin.sharedProjects().byRoot(mainRoot)
                        .map(shared -> GitHubProjectSettings.load(shared.id()).repository()).orElse(Optional.empty());
                target = resolveTarget(github.pullRequest(mainRoot, repository, number.get()),
                        number.get(), 20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return false;
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Could not identify the review's PR target; starting review without a PR association",
                        e);
                target = Optional.empty();
            }
        }
        Optional<PullRequestTarget> targetPullRequest = target;
        Path reused = worktree;
        handOff();
        ApplicationManager.getApplication().invokeLater(() ->
                openAndLaunch(from, mainRoot, reused, branch, picked, model, promptTiers, recordedTiers,
                        sphinxCommand,
                        tourKind, targetPullRequest, Optional.empty(), Optional.empty(), intent, settled),
                ModalityState.nonModal());
        return true;
    }

    /** A pasted URL must never inject a second review or a prompt into an unrelated session. */
    boolean focusOrRefuse(Project from, Path worktree, PullRequestTarget pr) {
        Optional<ManagedAgentSession> running = PullRequestReview.runningSessionFor(
                DrydockPluginService.getInstance().stateStore().state().sessions(), worktree);
        switch (occupancy(running, pr, REVIEW_SESSIONS::contains)) {
            case FREE -> {
                return false;
            }
            case SAME_REVIEW -> {
                joinRunningReview(from, running.orElseThrow());
                messenger.show(from, FOCUSED_NOTICE, Level.INFO);
            }
            case OCCUPIED -> report(from, "Another session is using " + worktree + ". Stop it before reviewing this PR.");
        }
        return true;
    }

    /** What a running session on the URL review's worktree means for it; see {@link #occupancy}. */
    enum Occupancy { FREE, SAME_REVIEW, OCCUPIED }

    /**
     * Pure: only a session this IDE started as a review ({@code startedAsReview}) of the same PR is
     * that review. A PR association alone is not: any task can be linked to the PR.
     */
    static Occupancy occupancy(Optional<ManagedAgentSession> running, PullRequestTarget pr,
                               Predicate<ManagedSessionId> startedAsReview) {
        if (running.isEmpty()) {
            return Occupancy.FREE;
        }
        return startedAsReview.test(running.get().id())
                && running.get().targetPullRequest().filter(pr::samePullRequest).isPresent()
                ? Occupancy.SAME_REVIEW : Occupancy.OCCUPIED;
    }

    /** Background: the explicit Run's one request against the session that owns the checkout. */
    private void runExplicit(Project from, DrydockPluginService plugin, Path mainRoot, String branch,
                             ManagedAgentSession running, ReviewIntent intent) {
        AgentExecutionRegistry executions = AgentExecutionRegistry.getInstance();
        ReviewRequest request = ReviewRequest.forBackend(plugin.initialization(), plugin::reviewBackend,
                executions::isRunning, kind -> plugin.registry().supportsSubagents(kind), executions::submitPrompt);
        Policy policy = target -> plugin.sharedProjects().byRoot(mainRoot)
                .filter(project -> !project.isRemote())
                .map(project -> (WorkflowResolution) new ProjectWorkflowResolver().resolve(project, target,
                        Cancellation.none()))
                .orElseGet(() -> new WorkflowResolution.Missing("project not registered"));
        RunResult result = explicitRun(request, policy, () -> plugin.reviewBackend().map(backend ->
                        new ReviewRequest.Delivery(backend.scopeAuthorizer(), backend.invocationBindings(),
                                id -> executions.execution(id).isPresent(), 1L, () -> 1L, Optional.empty())),
                intent, running, branch);
        messenger.show(from, result.text(), result.level());
    }

    /**
     * Background: a workbench Sphinx rerun of a URL review, sent to the session already running in
     * its checkout as Sphinx's PR command. The checkout is neither fetched nor re-verified under the
     * running agent; the command still goes only to a harness that has the sphinx plugin, and only
     * when the checkout's GitHub remotes name the PR's repository unambiguously, since the command
     * carries just the number. Either refusal is reported before the hand-off, so nothing is dropped.
     */
    private void sphinxRerun(Project from, DrydockPluginService plugin, Path worktree, String branch,
                             ManagedAgentSession running, PullRequestTarget pr) {
        Optional<SphinxReviewSupport> support = plugin.registry().sphinxReview(running.agentKind());
        if (support.isEmpty()) {
            report(from, "The " + AgentLabels.displayName(plugin.registry(), running.agentKind())
                    + " harness running " + branch + " has no sphinx plugin installed, so it cannot run the Sphinx review.");
            return;
        }
        boolean unambiguous;
        try {
            unambiguous = new PrReviewCheckout().canUseSphinx(worktree, pr);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Could not check the GitHub remotes of " + worktree, e);
            report(from, "Drydock could not check the GitHub remotes of " + branch + ": " + e.getMessage());
            return;
        }
        if (!unambiguous) {
            report(from, "Sphinx cannot safely identify this PR from the checkout's GitHub remotes.");
            return;
        }
        handOff();
        PullRequestReview.submitSphinxPrompt(from, running, support.get().reviewPullRequestPrompt(pr.number()));
    }

    /** Shows the model dialog on the EDT and waits for its answer; empty means do not review. */
    private Optional<PullRequestReview.ModelChoice> chooseModel(Project from, DrydockPluginService plugin,
                                                                AgentKind preselected,
                                                                Function<AgentKind, Optional<String>> lastUsedModel,
                                                                Function<AgentKind, ModelTiers> lastUsedTiers,
                                                                ProgressIndicator indicator) {
        CompletableFuture<PullRequestReview.ModelChoice> picked = new CompletableFuture<>();
        AtomicBoolean claimed = new AtomicBoolean();
        ApplicationManager.getApplication().invokeLater(() -> {
            if (!claimed.compareAndSet(false, true)) {
                return; // the waiter gave up before the dialog could open
            }
            try {
                if (picked.isDone() || from.isDisposed()) {
                    return;
                }
                ReviewModelDialog dialog = new ReviewModelDialog(from, plugin.registry().agents(), preselected,
                        lastUsedModel, lastUsedTiers, plugin.registry()::modelSuggestions,
                        plugin.registry()::supportsSubagents);
                boolean delivered = dialog.showAndGet()
                        ? picked.complete(new PullRequestReview.ModelChoice(dialog.acceptedAgent(),
                                dialog.acceptedModel(), dialog.acceptedTiers()))
                        : picked.cancel(false);
                if (!delivered) {
                    LOG.log(Level.INFO, "The review model dialog was answered after the review was abandoned");
                }
            } catch (RuntimeException e) {
                picked.completeExceptionally(e);
            } finally {
                picked.cancel(false); // no-op once settled; settles every other exit
            }
        }, ModalityState.nonModal());
        long openDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LAUNCH_TIMEOUT_SECONDS);
        return PullRequestReview.awaitModelChoice(picked, claimed,
                () -> indicator.isCanceled() || from.isDisposed(),
                System::nanoTime, openDeadline, DIALOG_POLL_MILLIS);
    }

    /** EDT: moves the running review's console into this window; nothing is relaunched. */
    private void joinRunningReview(Project from, ManagedAgentSession running) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (from.isDisposed()) {
                return; // the review keeps running in its hosting window; nothing to join here
            }
            AgentConsoles.showHere(from, running.id());
        }, ModalityState.nonModal(), from.getDisposed());
    }

    /**
     * EDT: picks the window that hosts the review -- {@code from}, or with
     * {@code window} the worktree's own window, raised or opened FIRST --
     * hosts the review console as a tab there, then starts the session with
     * the review prompt riding the launch, and opens that window's workbench
     * once armed, on the scope the agent posts into. The console and the
     * workbench share one window: a PR
     * review's workbench lives in its worktree's window, and a console left
     * behind in the window the gesture came from has to be hunted for. There
     * is nothing to clean up if the window closed meanwhile: the worktree
     * predates the gesture and outlives it.
     */
    private void openAndLaunch(Project from, Path mainRoot, Path worktree, String branch,
                               AgentKind agent, Optional<String> model, ModelTiers promptTiers,
                               Optional<ModelTiers> recordedTiers, Optional<String> sphinxPrompt,
                               ReviewTour.Kind kind, Optional<PullRequestTarget> targetPullRequest,
                               Optional<GhCliService.ReviewPullRequest> exactPr, Optional<RaiseOrOpenWindow.Scan> window,
                               Optional<ReviewIntent> intent, CompletableFuture<Void> settled) {
        if (from.isDisposed()) {
            LOG.log(Level.INFO, "The window was closed while the review of {0} was starting; {1} is untouched",
                    branch, worktree);
            settled.complete(null);
            return;
        }
        String displayName = displayName(branch);
        Optional<Project> hosting;
        try {
            hosting = window.isEmpty() ? Optional.of(from)
                    : RaiseOrOpenWindow.raiseOrOpen(from, worktree, displayName, window.get());
        } catch (RuntimeException e) {
            // The open runs before the launch now, so a throw here would otherwise skip every
            // completion below and leave the worktree's in-flight guard set until the IDE restarts:
            // each later review of it would be refused without a word.
            settled.complete(null);
            SessionDialogs.reportLaunchFailure(from, "open the window of " + displayName, e);
            return;
        }
        if (hosting.isEmpty()) {
            settled.complete(null); // raiseOrOpen said why in from: the folder is gone or no window opened
            return;
        }
        Project host = hosting.get();
        // A window Drydock just opened still has the IDE's README-on-first-open to come. Decided by
        // what the open did, not by the scan: a scanned window closed meanwhile is opened afresh.
        boolean freshWindow = openedNow(window.isPresent(), window.flatMap(RaiseOrOpenWindow.Scan::openWindow),
                host);
        // The explicit PR rides with the window to its workbench's Review menu, as the PR row's open
        // does. The workbench below is opened on an explicit scope, so the recorded PR does not
        // choose what it shows.
        if (window.isPresent()) {
            intent.ifPresent(value -> ReviewTabOpener.recordIntent(host, value));
        }
        // The sphinx command takes the fixed-prompt channel: a fixed prompt
        // needs no review backend; the harness runs its own review loop.
        PullRequestReview.ReviewPrompt prompt = sphinxPrompt
                .map(PullRequestReview.ReviewPrompt::fixed)
                .orElseGet(() -> PullRequestReview.ReviewPrompt.drydockReview(agent, promptTiers, model)
                        .asking(kind));
        if (sphinxPrompt.isEmpty()) {
            exactPr.ifPresent(prompt::forPullRequest);
        }
        CompletableFuture<ManagedAgentSession> launch;
        try {
            launch = SessionDialogs.launchSession(host, worktree, mainRoot, agent, displayName,
                    SessionMode.WRITES, prompt::resolve, freshWindow, model, recordedTiers,
                    new SessionDialogs.PreparedSessionCallback() { }, List.of(), Optional.empty(), targetPullRequest,
                    false, true);
        } catch (RuntimeException e) {
            settled.complete(null);
            SessionDialogs.reportLaunchFailure(host, "start the review session", e);
            return;
        }
        launch.whenComplete((started, error) -> {
            if (started != null) {
                REVIEW_SESSIONS.add(started.id());
                if (sphinxPrompt.isPresent()) {
                    SphinxFindingsRelay.arm(started.id());
                }
            }
            settled.complete(null);
        });
        ProgressManager.getInstance().run(new Task.Backgroundable(host,
                "Starting review of " + branch + "…", false) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                ManagedAgentSession started;
                try {
                    started = launch.get(START_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (ExecutionException e) {
                    SessionDialogs.reportLaunchFailure(host, "start the review session", e);
                    return;
                } catch (TimeoutException e) {
                    LOG.log(Level.WARNING, "The review session did not start within {0}s", START_TIMEOUT_SECONDS);
                    return;
                }
                AgentConsoles.focusConsoleLater(host, started.id());
                // The prompt rode on the launch; only its absence needs a word.
                Optional<String> absence = prompt.userMessage(displayName, holdsAccess(started));
                absence.ifPresent(message ->
                        ApplicationManager.getApplication().invokeLater(
                                () -> Messages.showWarningDialog(host, message, "Drydock"),
                                ModalityState.nonModal(), host.getDisposed()));
                if (absence.isEmpty()) {
                    // The review is armed: the prompt rode the launch and,
                    // for Drydock's instruction, the session holds the review
                    // tools. The console's window's Review tab is where the
                    // human watches it, through the sanctioned opener the
                    // Changes link uses, without its empty-review offer: this
                    // session is preparing that review, and accepting the
                    // offer would start a second.
                    // The workbench shows the exact scope the agent posts into: the one Drydock's
                    // instruction names, or for a sphinx review the one its findings are relayed into
                    // (SphinxFindingsRelay.scopeFor) -- the worktree's, even when this window is the
                    // main checkout's, and in a reused window whose workbench may still show an earlier
                    // scope, such as a PR-pinned one an earlier review's session holds.
                    Optional<Optional<ReviewScope>> opened = workbenchScope(sphinxPrompt.isPresent(),
                            () -> SphinxFindingsRelay.scopeFor(started), prompt.resolvedScope());
                    if (opened.isEmpty()) {
                        // Left to resolve its own scope, the workbench could pick that PR-pinned one and
                        // show none of Sphinx's findings: better no workbench than a misleading one.
                        ApplicationManager.getApplication().invokeLater(
                                () -> Messages.showWarningDialog(host, SPHINX_SCOPE_UNRESOLVED.formatted(displayName),
                                        "Drydock"),
                                ModalityState.nonModal(), host.getDisposed());
                        return;
                    }
                    Optional<ReviewScope> shown = opened.get();
                    ApplicationManager.getApplication().invokeLater(
                            () -> ReviewTabOpener.openWithoutOffer(host, Optional.of(started), shown),
                            ModalityState.nonModal(), host.getDisposed());
                }
            }
        });
    }

    /**
     * Whether the review's window was opened just now (pure): a window was asked for
     * ({@code windowed}) and the one hosting the review is not the window the scan found open.
     */
    static <W> boolean openedNow(boolean windowed, Optional<W> scanned, W host) {
        return windowed && scanned.filter(found -> found == host).isEmpty();
    }

    /** What a sphinx review whose scope did not resolve says instead of opening its workbench. */
    static final String SPHINX_SCOPE_UNRESOLVED = "The Sphinx review \"%s\" is running, but Drydock could not "
            + "resolve its review scope, so the workbench is not opened and Sphinx's findings may not be brought "
            + "into it. The details are in the IDE log.";

    /**
     * The scope the launch's workbench opens on (pure): outer empty means open none. A sphinx review
     * opens on the scope its findings are relayed into ({@code sphinxScope}, asked only for a sphinx
     * review), and on none when that did not resolve; Drydock's review opens on the scope its
     * instruction named, inner empty letting the opener mint the checkout's scope.
     */
    static <S> Optional<Optional<S>> workbenchScope(boolean sphinx, Supplier<Optional<S>> sphinxScope,
                                                    Optional<S> drydockScope) {
        if (!sphinx) {
            return Optional.of(drydockScope);
        }
        return sphinxScope.get().map(Optional::of);
    }

    /** The task-tree label of a worktree review: the branch it reviews, never a PR number. */
    static String displayName(String branch) {
        return "Review " + branch;
    }

    /** Whether the started session holds the review backend's MCP access — false when the backend is absent. */
    private static boolean holdsAccess(ManagedAgentSession started) {
        return DrydockPluginService.getInstance().reviewBackend()
                .map(backend -> backend.holdsAccess(started.id())).orElse(false);
    }

    private void report(Project project, String message) {
        messenger.show(project, message, Level.ERROR);
    }
}
