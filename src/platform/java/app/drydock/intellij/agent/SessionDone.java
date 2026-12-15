package app.drydock.intellij.agent;

import app.drydock.delayedtasks.SessionTaskCompletion;
import app.drydock.delayedtasks.TaskWorktreeUse;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PrState;
import app.drydock.git.GitStatusService;
import app.drydock.git.WorktreeService;
import app.drydock.git.WorktreeService.Worktree;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.DrydockSessionsListener;
import app.drydock.intellij.agent.SessionDonePlan.Choice;
import app.drydock.intellij.agent.SessionDonePlan.Risks;
import app.drydock.intellij.startup.DrydockStartupActivity;
import app.drydock.intellij.tasks.BacklogService;
import app.drydock.intellij.worktree.WorktreeErrors;
import app.drydock.tasks.TaskId;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.ui.Messages;
import org.jetbrains.annotations.NotNull;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * "Done with this task…", from the strip's {@code ⋯} or the Drydock tool
 * window: forget the task, or forget it and remove its worktree — closing
 * the task's session view (its console tab, in whichever window shows it),
 * never an IDE project window: a window hosts more than this task, and
 * closing it under the user's cursor was the old behavior that read as the
 * IDE quitting a project they did not ask to close.
 *
 * <p>What a removal would lose is worked out before the dialog opens:
 * uncommitted and untracked files, and commits not merged. "Merged" counts
 * the branch's PR recorded as merged in the session's persisted state --
 * which the pull-request poll writes as it observes the merge -- not only
 * ancestry, because a squash or rebase merge leaves commits "ahead" of main
 * that are merged all the same. A status that cannot be read never reads as
 * clean: it blocks the removal instead.</p>
 *
 * <p>The session's tasks are snapshotted before the dialog too, and on
 * acceptance their completions and run receipts commit BEFORE the session
 * is deleted (T30a); a failed save blocks the deletion, and cancelling
 * the dialog writes nothing.</p>
 *
 * <p>Everything blocking runs in a background task with the IDE's own
 * progress, and every path out of that task ends it (AGENTS.md).</p>
 */
public final class SessionDone {

    private static final Logger LOG = System.getLogger(SessionDone.class.getName());

    /** Bounded wait for the status queries; they are local git reads. */
    private static final long QUERY_TIMEOUT_SECONDS = 15;

    /** Bounded wait for {@code git worktree remove}; deleting a large tree takes time. */
    private static final long REMOVE_TIMEOUT_SECONDS = 120;

    private SessionDone() {
    }

    /** Resolves, asks, and acts. {@code from} is the window the request came from. */
    public static void show(Project from, ManagedAgentSession session) {
        if (SessionTransfer.inProgress(session.id())) {
            Messages.showInfoMessage(from, "This session is being transferred.", "Drydock");
            return;
        }
        ProgressManager.getInstance().run(new Task.Backgroundable(from, "Checking worktree…", true) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                SessionTaskCompletion completion = captureTasks(session);
                Resolved resolved = resolve(session, completion);
                ApplicationManager.getApplication().invokeLater(() -> {
                    SessionDoneDialog dialog = new SessionDoneDialog(from, resolved.inputs());
                    if (dialog.showAndGet()) {
                        perform(from, session, dialog.choice(), dialog.deleteBranch(), resolved, completion,
                                dialog.selectedTasks());
                    }
                    // Cancelled: nothing was captured that writes, so there is
                    // nothing to undo -- cancelling the dialog writes nothing.
                }, ModalityState.nonModal(), from.getDisposed());
            }
        });
    }

    private record Resolved(SessionDoneDialog.Inputs inputs, Optional<Path> mainCheckout) {
    }

    /** The pre-dialog task snapshot (T30a), captured once off the EDT with the live catalog
     * ids; a store that cannot be read degrades to no tasks, never to a broken flow. Also
     * the bulk cleanup's capture ({@link SessionDoneBulk}), one per session. */
    static SessionTaskCompletion captureTasks(ManagedAgentSession session) {
        try {
            DrydockPluginService plugin = DrydockPluginService.getInstance();
            Set<String> live = plugin.stateStore().state().sessions().stream()
                    .map(row -> row.id().toString())
                    .collect(Collectors.toUnmodifiableSet());
            return SessionTaskCompletion.capture(plugin.taskService().root(), live,
                    session.id().toString(), session.workingDirectory());
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, () -> "Could not capture the tasks of " + session.id() + ": " + e);
            return SessionTaskCompletion.captureFailed(session.id().toString(), session.workingDirectory(),
                    "Drydock tasks could not be read: " + WorktreeErrors.visibleMessage(e));
        }
    }

    private static Resolved resolve(ManagedAgentSession session, SessionTaskCompletion completion) {
        Path directory = WorktreeService.canonical(session.workingDirectory());
        List<String> otherTasks = DrydockPluginService.getInstance().stateStore().state().sessions().stream()
                .filter(other -> !other.id().equals(session.id()))
                // A Q&A row is the checkout's permanent fixture, not another
                // session to forget first; it never blocks a removal offer.
                .filter(other -> !other.editorQa())
                .filter(other -> WorktreeService.canonical(other.workingDirectory()).equals(directory))
                .map(ManagedAgentSession::displayName)
                .toList();
        try (WorktreeService worktrees = new WorktreeService(); GitStatusService git = new GitStatusService()) {
            List<Worktree> listed = worktrees.list(directory).get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            Optional<Worktree> own = listed.stream()
                    .filter(worktree -> WorktreeService.canonical(worktree.path()).equals(directory))
                    .findFirst();
            Optional<Path> mainCheckout = listed.stream()
                    .filter(Worktree::mainCheckout)
                    .map(Worktree::path)
                    .findFirst();
            Optional<String> blocker = SessionDonePlan.removalBlocker(
                    own.map(Worktree::mainCheckout).orElse(false), own.isPresent() && mainCheckout.isPresent(),
                    otherTasks);
            // T41: a live dependent session still using this worktree as
            // prerequisite context blocks the removal offer before the
            // dialog opens -- the warn and the prevent in one place, from
            // the receipts, off the EDT. The removal path rechecks under the
            // claim, so a consumer arriving after the dialog cannot slip in.
            blocker = blocker.or(() -> TaskWorktreeUse.guard(
                    DrydockPluginService.getInstance().taskService().root(), directory, liveSessionIds()));
            Optional<String> branch = own.flatMap(Worktree::branch);
            Risks risks = new Risks(0, 0, 0, true);
            if (blocker.isEmpty()) {
                // Only for a removable tree: the risks are the removal's warning.
                risks = risks(git, worktrees, directory, mainCheckout.orElseThrow(), own.get(), branch,
                        session.prState() == PrState.MERGED);
            }
            return new Resolved(new SessionDoneDialog.Inputs(risks, blocker,
                    blocker.isEmpty() ? branch : Optional.empty(), completion.tasks(),
                    Optional.ofNullable(completion.captureProblem())), mainCheckout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unknown("Interrupted while checking the worktree.", completion);
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            // Never "clean" by default: a status that could not be read must
            // not become an offer to remove without a data-loss warning.
            LOG.log(Level.WARNING, () -> "Could not inspect the worktree of " + session.id() + ": " + e);
            return unknown("Could not read the worktree's status: " + WorktreeErrors.visibleMessage(e),
                    completion);
        }
    }

    private static Risks risks(GitStatusService git, WorktreeService worktrees, Path directory, Path main,
                               Worktree own, Optional<String> branch, boolean prMerged)
            throws InterruptedException, ExecutionException, TimeoutException {
        List<String> status = worktrees.uncommittedChanges(directory).get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .stream()
                .filter(line -> !SessionDonePlan.isIdeProjectFile(line))
                .toList();
        int untracked = (int) status.stream().filter(line -> line.startsWith("??")).count();
        int uncommitted = status.size() - untracked;
        if (branch.isEmpty()) {
            // Detached: nothing to be merged or not; only the files count.
            return new Risks(uncommitted, untracked, 0, true);
        }
        String defaultBranch = git.defaultBranch(main).get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS).orElse("main");
        String base = remoteRefExists(git, main, "origin/" + defaultBranch) ? "origin/" + defaultBranch
                : defaultBranch;
        boolean merged = own.merged() || prMerged
                || git.isAncestor(main, branch.get(), base).get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        int ahead = merged ? 0
                : git.getChangeSummary(directory, base).get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS).commitsAhead();
        return new Risks(uncommitted, untracked, ahead, merged);
    }

    /** Whether {@code ref} resolves: a ref is its own ancestor exactly when it exists. */
    private static boolean remoteRefExists(GitStatusService git, Path main, String ref)
            throws InterruptedException, TimeoutException {
        try {
            return git.isAncestor(main, ref, ref).get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return false;
        }
    }

    private static Resolved unknown(String reason, SessionTaskCompletion completion) {
        return new Resolved(new SessionDoneDialog.Inputs(new Risks(0, 0, 0, true), Optional.of(reason),
                Optional.empty(), completion.tasks(), Optional.ofNullable(completion.captureProblem())),
                Optional.empty());
    }

    /** The live catalog session ids (T07: a session id is live while the catalog holds its row).
     * Also the bulk cleanup's membership check for its post-deletion worktree guards.
     * Q&A rows never hold a worktree: they carry no task claims, so naming them
     * would only block a removal no receipt backs. */
    static Set<String> liveSessionIds() {
        return DrydockPluginService.getInstance().stateStore().state().sessions().stream()
                .filter(row -> !row.editorQa())
                .map(row -> row.id().toString())
                .collect(Collectors.toUnmodifiableSet());
    }

    private static void perform(Project from, ManagedAgentSession session, Choice choice, boolean deleteBranch,
                                Resolved resolved, SessionTaskCompletion completion, Set<TaskId> selected) {
        ProgressManager.getInstance().run(new Task.Backgroundable(from, "Forgetting task…", false) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                // The completions and receipts commit BEFORE the session is
                // deleted (the plan's hard ordering); a worktree that is about
                // to be removed is reserved first so nothing can race it (T41
                // consumes the reservation; a blocked delete releases it).
                if (choice == Choice.FORGET_AND_REMOVE) {
                    completion.reservePendingWorktreeRemoval();
                }
                SessionTaskCompletion.Result committed = completion.commit(selected);
                if (!committed.deletionAllowed()) {
                    completion.releaseWorktreeRemovalReservation();
                    report(from, "Could not save this session's task completions, so it was NOT forgotten: "
                            + reasons(committed));
                    return;
                }
                CompletableFuture<Void> forgetting;
                try {
                    forgetting = forgetConfirmed(from, session.id());
                } catch (RuntimeException e) {
                    completion.releaseWorktreeRemovalReservation();
                    report(from, "Could not forget this task: " + WorktreeErrors.visibleMessage(e));
                    return;
                }
                // The deletion's own outcome decides what happens next, so the
                // dialog's verdict can never contradict it: a wait that runs
                // out says the removal is still in progress, and the worktree
                // step (holding its reservation) follows the late success.
                awaitRemoval(forgetting, QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS, new RemovalOutcome() {
                    @Override
                    public void removed(boolean late) {
                        ApplicationManager.getApplication().invokeLater(() -> {
                            // Both choices close only the task's session view (its
                            // console tab, wherever it is shown); IDE project windows
                            // stay open -- a window hosts more than this task.
                            closeConsoleTabs(session);
                            if (choice == Choice.FORGET) {
                                return;
                            }
                            removeWorktree(session, deleteBranch, resolved, completion);
                        }, ModalityState.nonModal());
                    }

                    @Override
                    public void failed(Throwable cause, boolean late) {
                        completion.releaseWorktreeRemovalReservation();
                        report(from, "Could not forget this task: " + WorktreeErrors.visibleMessage(cause));
                    }

                    @Override
                    public void stillRunning() {
                        inform(from, "Forgetting this task is taking longer than expected; the removal is still "
                                + "in progress and will finish in the background.");
                    }
                });
            }
        });
    }

    /**
     * What a bounded wait on a session removal learned. The wait never
     * cancels the removal: exactly one of {@link #removed} or {@link #failed}
     * reports its real outcome, {@code late} after {@link #stillRunning}.
     */
    interface RemovalOutcome {
        void removed(boolean late);

        void failed(Throwable cause, boolean late);

        /** The wait ended (timed out or interrupted) before the removal did. */
        void stillRunning();
    }

    /**
     * Waits up to {@code timeout} for {@code removal}, then hands its outcome
     * to {@code outcome}. A wait that ends first reports {@code stillRunning}
     * and the real outcome follows when the removal settles, so success and
     * failure reporting cannot diverge from what the removal actually did.
     * An interrupt keeps the thread's flag set. Also the bulk cleanup's wait.
     */
    static void awaitRemoval(CompletableFuture<Void> removal, long timeout, TimeUnit unit, RemovalOutcome outcome) {
        try {
            removal.get(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            settleLate(removal, outcome);
            return;
        } catch (TimeoutException e) {
            settleLate(removal, outcome);
            return;
        } catch (ExecutionException e) {
            outcome.failed(e.getCause() == null ? e : e.getCause(), false);
            return;
        } catch (RuntimeException e) {
            // A cancelled removal settles here (CancellationException).
            outcome.failed(e, false);
            return;
        }
        outcome.removed(false);
    }

    private static void settleLate(CompletableFuture<Void> removal, RemovalOutcome outcome) {
        outcome.stillRunning();
        removal.whenComplete((ignored, error) -> {
            if (error == null) {
                outcome.removed(true);
            } else {
                outcome.failed(error instanceof CompletionException && error.getCause() != null
                        ? error.getCause() : error, true);
            }
        });
    }

    static CompletableFuture<Void> forgetConfirmed(Project from, ManagedSessionId session) {
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        Optional<Path> worktree = plugin.stateStore().state().sessions().stream()
                .filter(candidate -> candidate.id().equals(session))
                .map(ManagedAgentSession::workingDirectory)
                .findFirst();
        return notifyOnRemoval(DrydockStartupActivity.sessions(from).deleteSession(session), () -> {
            BacklogService.sessionDone(session);
            worktree.ifPresent(dir -> plugin.ideProjectManager()
                    .ifPresent(manager -> plugin.executor().execute(() -> manager.sessionDone(session, dir))));
        });
    }

    static CompletableFuture<Void> notifyOnRemoval(CompletableFuture<Void> removal, Runnable onSuccess) {
        // Timing out the UI's wait does not cancel deletion. Notify on actual success,
        // even if the dialog's background task has already stopped waiting.
        return removal.thenRun(onSuccess);
    }

    /** One line per failure of the completions commit (T30a); also the bulk cleanup's report. */
    static String reasons(SessionTaskCompletion.Result committed) {
        return committed.failures().stream()
                .map(failure -> (failure.task() == null ? "" : "task '" + failure.task().text() + "': ")
                        + failure.reason())
                .collect(Collectors.joining("; "));
    }

    /**
     * The forgotten session no longer has a useful editor, wherever it was
     * hosted. Each open window's host controller empties that session's pane
     * and, when the forgotten session was shown in a slot, picks up the next
     * remaining catalog session (or, with none left, lets the emptied slot's
     * placeholder say there are no active sessions). The shared host document
     * stays open: a window hosts more than this task. The per-UUID legacy
     * file is still closed as documented permanent legacy cleanup: legacy
     * files stay resolvable and restorable, and inert placeholders may exist
     * until migration closes them. EDT only. Also the bulk cleanup's tab
     * close, once for every session it forgot.
     */
    static void closeConsoleTabs(ManagedAgentSession session) {
        AgentConsoleFile file = AgentConsoleFileSystem.getInstance().fileFor(session.id());
        for (Project open : ProjectManager.getInstance().getOpenProjects()) {
            if (!open.isDisposed()) {
                SessionHostController.getInstance(open).sessionDone(session.id());
                FileEditorManager.getInstance(open).closeFile(file);
            }
        }
    }

    private static void removeWorktree(ManagedAgentSession session, boolean deleteBranch, Resolved resolved,
            SessionTaskCompletion completion) {
        Path directory = session.workingDirectory();
        Path mainCheckout = resolved.mainCheckout().orElseThrow();
        Optional<String> branch = deleteBranch ? resolved.inputs().branch() : Optional.empty();
        ProgressManager.getInstance().run(new Task.Backgroundable(null, "Removing worktree…", false) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                // T41: the recheck runs under the reservation (claimed after
                // the dialog's warning) just before the deletion, so a
                // dependent launch that arrived since the dialog cannot lose
                // its context silently. A refusal keeps the folder -- the
                // done statuses and the forget already committed are a
                // separate, earlier step and stay committed.
                Optional<String> refusal = TaskWorktreeUse.guard(
                        DrydockPluginService.getInstance().taskService().root(), directory, liveSessionIds());
                if (refusal.isPresent()) {
                    report(null, "The worktree was not removed: " + refusal.get());
                    return;
                }
                try (WorktreeService worktrees = new WorktreeService()) {
                    // Choosing "Forget + remove worktree" authorizes deleting
                    // the folder. Always use the lock-preserving force mode:
                    // the status shown in the dialog is only a snapshot, and
                    // intentionally omits IntelliJ's own .idea/.iml files.
                    // Selecting the plain path from that filtered snapshot
                    // made those files (or a later edit) turn the confirmed
                    // removal into WorktreeNotCleanException. A deliberate
                    // worktree lock remains a blocker.
                    worktrees.removeDiscardingChanges(mainCheckout, directory, branch)
                            .get(REMOVE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    // The task tree rebuilt when the row was forgotten, before
                    // the folder was gone, and listed it as an idle worktree.
                    DrydockSessionsListener.publishChanged();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | TimeoutException | RuntimeException e) {
                    LOG.log(Level.WARNING, () -> "Could not remove worktree " + directory + ": " + e);
                    report(null, "Could not remove " + directory + ": " + WorktreeErrors.visibleMessage(e));
                } finally {
                    // The removal path this reservation waited for has run,
                    // one way or another: consume it (T30a/T41 boundary).
                    completion.releaseWorktreeRemovalReservation();
                }
            }
        });
    }

    private static void report(Project project, String message) {
        ApplicationManager.getApplication().invokeLater(
                () -> Messages.showErrorDialog(project, message, "Drydock"), ModalityState.nonModal());
    }

    private static void inform(Project project, String message) {
        ApplicationManager.getApplication().invokeLater(
                () -> Messages.showInfoMessage(project, message, "Drydock"), ModalityState.nonModal());
    }
}
