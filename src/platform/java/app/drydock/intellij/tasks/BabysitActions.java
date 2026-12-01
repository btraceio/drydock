package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.babysit.BabysitInstructions;
import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitState;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PullRequestTarget;
import app.drydock.git.GhCliService;
import app.drydock.git.GhCliService.BranchPullRequest;
import app.drydock.git.GhCliService.PrInfo.PrLifecycle;
import app.drydock.git.GitStatusService;
import app.drydock.git.WorktreeService;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.session.DrydockSessionService.BabysitLaunch;
import app.drydock.intellij.session.DrydockSessionService.BabysitStartRefusedException;
import app.drydock.intellij.startup.DrydockStartupActivity;
import app.drydock.intellij.tasks.TaskNode.TaskRow;
import app.drydock.intellij.worktree.WorktreeErrors;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import org.jetbrains.annotations.NotNull;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The human's babysitting commands on a session row: Babysit PR (the
 * branch PR of a session with no explicit target), Babysit Assigned PR (the
 * explicit target of one that has it), Stop Babysitting, and the jumps
 * between a babysitter and its watched session. Applicability is pure over
 * the carried row ({@link TaskRow#babysit()}, {@link
 * TaskRow#branchPullRequest()} and the session's target), so the
 * menu layout and each action's own {@code update} answer alike; the
 * single writer's own refusals ({@code startBabysitter}'s re-check inside its
 * transform) stay the authority against a row older than the state.
 */
final class BabysitActions {

    private static final Logger LOG = System.getLogger(BabysitActions.class.getName());

    /** How long the start's refusal checks and pairing reservation may take. */
    private static final long RESERVE_TIMEOUT_SECONDS = 60;
    /** How long the progress stays up for the worktree add and the launch; a late failure still reports. */
    private static final long LAUNCH_WAIT_SECONDS = 180;
    private static final long STOP_TIMEOUT_SECONDS = 30;

    /** Sessions with a babysitting start or stop in flight: a second click is refused, the action greyed. */
    private static final Set<ManagedSessionId> BUSY = ConcurrentHashMap.newKeySet();

    private BabysitActions() {
    }

    /** Whether no babysitting start or stop is in flight for {@code session}. Memory-only. */
    static boolean available(ManagedSessionId session) {
        return !BUSY.contains(session);
    }

    /**
     * Pure. The guards both start candidates share: a local agent session
     * with no part in any engagement (not babysat already, not a babysitter
     * itself).
     */
    private static boolean startableSession(TaskRow row) {
        return row.session().workspaceBox().isEmpty() && row.session().agentKind() != AgentKind.TERMINAL
                && row.babysit().isEmpty();
    }

    /**
     * Pure. The pull request a Babysit PR would watch: the row's branch
     * PR from the badge join while it is OPEN and its head branch is a plain
     * ref name, for a session with no explicit PR target -- a targeted
     * row's PR badge is its target's, not a branch PR the live join (which
     * skips targeted sessions) could ever re-confirm; Babysit Assigned PR
     * covers it. A babysitter's detached worktree resolves no branch PR
     * anyway.
     */
    static Optional<BranchPullRequest> startablePullRequest(TaskRow row) {
        if (!startableSession(row) || row.session().targetPullRequest().isPresent()) {
            return Optional.empty();
        }
        return row.branchPullRequest()
                .filter(pr -> pr.state() == PrLifecycle.OPEN && GitStatusService.isRefComponent(pr.headRefName()));
    }

    /**
     * Pure. The assigned pull request a Babysit Assigned PR would watch: the
     * session's explicit target, whenever it has one -- the target, not the
     * branch, is what a targeted session names, so it is the only start such
     * a row offers. The head branch is resolved live at the click.
     */
    static Optional<PullRequestTarget> assignedTarget(TaskRow row) {
        if (!startableSession(row)) {
            return Optional.empty();
        }
        return row.session().targetPullRequest();
    }

    /** Pure. Whether Babysit PR applies to {@code row}. */
    static boolean offersStart(TaskRow row) {
        return startablePullRequest(row).isPresent();
    }

    /** Pure. Whether Babysit Assigned PR applies to {@code row}. */
    static boolean offersAssignedStart(TaskRow row) {
        return assignedTarget(row).isPresent();
    }

    /** Pure. Whether Stop Babysitting applies: the row is either side of an active engagement. */
    static boolean stoppable(TaskRow row) {
        return row.babysit().filter(SessionBabysit::active).isPresent();
    }

    /** Pure. Whether Go to Babysitter applies: the row is a watched session (always an active engagement). */
    static boolean showsBabysitter(TaskRow row) {
        return row.babysit().filter(part -> part.role() == SessionBabysit.Role.WATCHED).isPresent();
    }

    /**
     * Pure. Whether Go to Watched Session applies: the row is a babysitter
     * of an ended engagement. An active engagement's babysitter is nested
     * beneath its watched session (or hidden entirely, when the watched row
     * shows nowhere), so the jump is redundant there.
     */
    static boolean showsWatched(TaskRow row) {
        return row.babysit()
                .filter(part -> part.role() == SessionBabysit.Role.BABYSITTER && !part.active()).isPresent();
    }

    /** Pure. The start action's label for the row: {@code Babysit PR #12}, or the plain label when none applies. */
    static String startText(TaskRow row) {
        return startablePullRequest(row).map(pr -> "Babysit PR #" + pr.number()).orElse("Babysit This PR");
    }

    /** Pure. The assigned start's label: {@code Babysit assigned PR #12}, or the plain label when none applies. */
    static String assignedStartText(TaskRow row) {
        return assignedTarget(row).map(target -> "Babysit assigned PR #" + target.number())
                .orElse("Babysit Assigned PR");
    }

    /** Pure. The stop confirmation's question, naming the engagement that will actually stop. */
    static String stopQuestion(BabysitPairing pairing) {
        return "Stop babysitting PR #" + pairing.prNumber() + "? The babysitter's agent is stopped and"
                + " nothing watches the pull request any more. Its session stays until you remove it with Done.";
    }

    /** Pure. The active engagement {@code session} is either side of in {@code state}: what a Stop now ends. */
    static Optional<BabysitPairing> currentEngagement(ApplicationState state, ManagedSessionId session) {
        return state.pairings().stream()
                .filter(pairing -> pairing.state() != BabysitState.STOPPED && pairing.involves(session))
                .findFirst();
    }

    /**
     * Pure. Why a start clicked on a row whose badge showed {@code clicked}
     * must not go on, given what the live session → branch → PR join
     * resolves now ({@code live}); empty when they agree and the PR is still
     * OPEN on a plain branch name. The badge is a cache; only the live join
     * authorizes a launch.
     */
    static Optional<String> staleStartReason(BranchPullRequest clicked, Optional<BranchPullRequest> live) {
        if (live.isEmpty()) {
            return Optional.of("this session's branch no longer resolves to PR #" + clicked.number() + ".");
        }
        BranchPullRequest now = live.get();
        if (now.number() != clicked.number()) {
            return Optional.of("this session's branch now resolves to PR #" + now.number() + ", not #"
                    + clicked.number() + ". Try again from the refreshed row.");
        }
        if (now.state() != PrLifecycle.OPEN) {
            return Optional.of("PR #" + now.number() + " is " + now.state().name().toLowerCase(Locale.ROOT)
                    + " now, not open.");
        }
        if (!now.headRefName().equals(clicked.headRefName()) || !GitStatusService.isRefComponent(now.headRefName())) {
            return Optional.of("PR #" + now.number() + "'s head branch changed since the row was shown. Try again"
                    + " from the refreshed row.");
        }
        return Optional.empty();
    }

    /**
     * Pure. Why a start clicked on a row whose session was assigned {@code
     * clicked} must not go on, given the session as the state holds it now
     * ({@code live}); empty while it still names exactly that target. The
     * row is a snapshot; a reassignment or a cleared target since the menu
     * was built must not launch on the old one.
     */
    static Optional<String> staleAssignmentReason(PullRequestTarget clicked, Optional<ManagedAgentSession> live) {
        if (live.isEmpty()) {
            return Optional.of("this session no longer exists.");
        }
        Optional<PullRequestTarget> now = live.get().targetPullRequest();
        if (now.isEmpty()) {
            return Optional.of("this session is no longer assigned a pull request.");
        }
        if (!now.get().equals(clicked)) {
            return Optional.of("this session is now assigned " + now.get().url() + ", not " + clicked.url()
                    + ". Try again from the refreshed row.");
        }
        return Optional.empty();
    }

    /**
     * Pure. Why a clicked assigned PR must not go on, given the live
     * by-number read in the session's repository; empty when it may ({@link
     * AssignedPullRequestStart#refusal}, the MCP start's own rule). The
     * assigned PR is the identity a targeted session names, so there is no
     * stale badge to agree with: the read itself is the authorization once
     * it is the target, and a head branch changed since the menu was built
     * is simply the head the babysitter starts on.
     */
    static Optional<String> assignedStartRefusal(PullRequestTarget target, Optional<BranchPullRequest> live) {
        return AssignedPullRequestStart.refusal(target, live).map(reason -> refusalText(target, reason));
    }

    private static String refusalText(PullRequestTarget target, String reason) {
        return "Could not start a babysitter for PR #" + target.number() + ": " + reason;
    }

    /**
     * Memory-only. Claims {@code row}'s assigned start: its target when it
     * offers one and no other babysitting start or stop is in flight for the
     * session, which is then busy until {@link #release}; empty otherwise.
     */
    static Optional<PullRequestTarget> claimAssignedStart(TaskRow row) {
        return assignedTarget(row).filter(target -> BUSY.add(row.session().id()));
    }

    /** Memory-only. Ends {@code session}'s in-flight babysitting start or stop. */
    static void release(ManagedSessionId session) {
        BUSY.remove(session);
    }

    /**
     * EDT. Starts a babysitter for {@code row}'s pull request under a
     * background progress: first the live session → branch → PR join
     * ({@link SessionPullRequestLookup}, the badge's own) must still resolve
     * the clicked PR, OPEN, on the same head branch ({@link
     * #staleStartReason}) -- the badge is a cache --; then the refusal checks
     * and the pairing reservation (a refusal is reported with its own
     * reason), then -- with the progress still up -- the detached worktree
     * and the agent launch. A launch still running when the wait ends keeps
     * going; its failure is reported when it lands.
     */
    static void start(Project project, TaskRow row) {
        BranchPullRequest pullRequest = startablePullRequest(row).orElse(null);
        ManagedSessionId watched = row.session().id();
        if (pullRequest == null || !BUSY.add(watched)) {
            return;
        }
        int number = pullRequest.number();
        ProgressManager.getInstance().run(new Task.Backgroundable(project,
                "Starting a babysitter for PR #" + number + "…", false) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    Optional<String> stale = staleStartReason(pullRequest, livePullRequestOf(plugin(), watched));
                    if (stale.isPresent()) {
                        report(project, "Could not start a babysitter for PR #" + number + ": " + stale.get());
                        return;
                    }
                    launchSteps(project, watched, number, pullRequest.headRefName(), indicator);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | TimeoutException | RuntimeException e) {
                    LOG.log(Level.WARNING, "The babysitter for " + watched + " (PR #" + number + ") did not start", e);
                    report(project, startFailure(number, e));
                } finally {
                    BUSY.remove(watched);
                }
            }
        });
    }

    /**
     * EDT. Starts a babysitter for {@code row}'s assigned pull request
     * under a background progress: the session as the state holds it now
     * must still be assigned the clicked target ({@link
     * #staleAssignmentReason}), then the live by-number read (one {@code gh
     * pr view} in the session's own repository) must answer that very PR,
     * OPEN, with a plain head branch ({@link #assignedStartRefusal}), then
     * the same launch the branch candidate takes. The PR's current head is
     * what the babysitter starts on.
     */
    static void startAssigned(Project project, TaskRow row) {
        PullRequestTarget target = claimAssignedStart(row).orElse(null);
        if (target == null) {
            return;
        }
        ManagedSessionId watched = row.session().id();
        int number = target.number();
        ProgressManager.getInstance().run(new Task.Backgroundable(project,
                "Starting a babysitter for PR #" + number + "…", false) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    ApplicationState state = plugin().stateStore().state();
                    Optional<ManagedAgentSession> session = state.sessions().stream()
                            .filter(candidate -> candidate.id().equals(watched))
                            .findFirst();
                    Optional<String> stale = staleAssignmentReason(target, session);
                    if (stale.isPresent()) {
                        report(project, refusalText(target, stale.get()));
                        return;
                    }
                    Optional<Path> root = AssignedPullRequestStart.repositoryRootOf(state, session.orElseThrow());
                    if (root.isEmpty()) {
                        report(project, refusalText(target, AssignedPullRequestStart.REPOSITORY_GONE));
                        return;
                    }
                    Optional<BranchPullRequest> live = liveAssignedPullRequest(watched, root.get(), number);
                    Optional<String> refusal = assignedStartRefusal(target, live);
                    if (refusal.isPresent()) {
                        report(project, refusal.get());
                        return;
                    }
                    launchSteps(project, watched, number, live.orElseThrow().headRefName(), indicator);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | TimeoutException | RuntimeException e) {
                    LOG.log(Level.WARNING, "The babysitter for " + watched + " (PR #" + number + ") did not start", e);
                    report(project, startFailure(number, e));
                } finally {
                    release(watched);
                }
            }
        });
    }

    /**
     * Blocking (the reservation and the launch wait): the launch half of a
     * start, shared by the branch and the assigned candidates. The caller
     * owns the BUSY guard and the refusal checks.
     */
    private static void launchSteps(Project project, ManagedSessionId watched, int number, String headBranch,
                                    ProgressIndicator indicator)
            throws ExecutionException, InterruptedException, TimeoutException {
        Path instructions = BabysitInstructions.fileFor(plugin().baseDir(), watched, number);
        BabysitLaunch launch = DrydockStartupActivity.sessions(project)
                .startBabysitter(watched, number, headBranch, instructions)
                .get(RESERVE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        indicator.setText("Checking out PR #" + number + " and starting the babysitter…");
        try {
            launch.started().get(LAUNCH_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException slow) {
            launch.started().whenComplete((ignored, failure) -> {
                if (failure != null) {
                    report(project, startFailure(number, failure));
                }
            });
        }
    }

    /** The plugin service, once per background step: every caller runs off the EDT. */
    private static DrydockPluginService plugin() {
        return DrydockPluginService.getInstance();
    }

    /** Blocking (one git probe, one gh listing): {@code session}'s PR through the live join, as the badge's. */
    private static Optional<BranchPullRequest> livePullRequestOf(DrydockPluginService plugin, ManagedSessionId session) {
        Optional<ManagedAgentSession> row = plugin.stateStore().state().sessions().stream()
                .filter(candidate -> candidate.id().equals(session))
                .findFirst();
        if (row.isEmpty()) {
            return Optional.empty();
        }
        try (GhCliService github = new GhCliService(); WorktreeService worktrees = new WorktreeService()) {
            return SessionPullRequestLookup.pullRequestOf(row.get(), plugin.sharedProjects().projects(), worktrees,
                    github);
        }
    }

    /**
     * Blocking (one gh read): PR {@code number}, by number, in the
     * repository at {@code root} -- the session's own, the one the
     * babysitter's worktree checks out of -- through the fork-gated read, so
     * a fork's head branch cannot reach a checkout. A failed read is empty,
     * the refusal's input, never another PR.
     */
    private static Optional<BranchPullRequest> liveAssignedPullRequest(ManagedSessionId session, Path root,
                                                                       int number) {
        try (GhCliService github = new GhCliService()) {
            return github.sameRepositoryPullRequest(root,
                            SessionPullRequestLookup.repositoryOf(root, plugin().sharedProjects().projects()), number)
                    .get(AssignedPullRequestStart.READ_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException | TimeoutException e) {
            LOG.log(Level.WARNING, () -> "Could not read the assigned PR #" + number + " of " + session, e);
            return Optional.empty();
        }
    }

    /** Pure. What a failed start says: a refusal's own reason, else the visible cause. */
    static String startFailure(int number, Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof BabysitStartRefusedException refused) {
            return "Could not start a babysitter for PR #" + number + ": " + refused.reason().message();
        }
        if (cause instanceof TimeoutException) {
            return "Could not start a babysitter for PR #" + number + ": Drydock did not answer in time.";
        }
        return "Could not start a babysitter for PR #" + number + ": " + WorktreeErrors.visibleMessage(cause);
    }

    /**
     * EDT. Asks, then ends the active engagement {@code row} is either side
     * of, under a background progress; a failure is reported in a dialog.
     * The engagement is resolved from the state as it is at the click
     * (memory-only), not from the row's cached badge: the dialog names the
     * engagement that will actually stop, and the stop is addressed to that
     * engagement's babysitter, so a replacement engagement started since the
     * dialog opened is not the one stopped.
     */
    static void stop(Project project, TaskRow row) {
        if (row.babysit().filter(SessionBabysit::active).isEmpty()) {
            return;
        }
        BabysitPairing current = currentEngagement(DrydockPluginService.getInstance().stateStore().state(),
                row.session().id()).orElse(null);
        if (current == null) {
            return;
        }
        if (Messages.showOkCancelDialog(project, stopQuestion(current), "Stop Babysitting", "Stop", "Cancel",
                null) != Messages.OK) {
            return;
        }
        ManagedSessionId session = current.babysitterId();
        if (!BUSY.add(session)) {
            return;
        }
        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Stopping the babysitter…", false) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    DrydockStartupActivity.sessions(project).stopBabysitting(session)
                            .get(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | TimeoutException | RuntimeException e) {
                    LOG.log(Level.WARNING, "Could not stop babysitting for " + session, e);
                    report(project, "Could not stop babysitting: " + WorktreeErrors.visibleMessage(e));
                } finally {
                    BUSY.remove(session);
                }
            }
        });
    }

    /** The PR-review error dialog: on the EDT, non-modal, dropped with the window. */
    private static void report(Project project, String message) {
        ApplicationManager.getApplication().invokeLater(
                () -> Messages.showErrorDialog(project, message, "Drydock"), ModalityState.nonModal(),
                project.getDisposed());
    }
}
