package app.drydock.intellij.tasks;

import app.drydock.delayedtasks.DelayedTaskService;
import app.drydock.delayedtasks.MergedTaskCleanup;
import app.drydock.domain.ManagedSessionId;
import app.drydock.git.WorktreeService;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.startup.DrydockStartupActivity;
import app.drydock.intellij.worktree.WorktreeErrors;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import org.jetbrains.annotations.NotNull;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * "Clean Up Merged Tasks…" on a project row: the merged-but-not-done
 * classification ({@link app.drydock.tasks.MergedTaskRules} over the task
 * store, the run receipts, the catalog's PR states and one merged-PR
 * listing) turned into one dialog, and the confirmed selection executed by
 * {@link MergedTaskCleanup}: every selected task is marked done under the
 * HUMAN actor -- the dialog's confirm is that human act -- and loses its
 * worktree and {@code dd/} branch when the user asked for it; orphan
 * worktrees and merged branches go with the same pass. A worktree the
 * not-clean guard refuses is kept and named in the report, never forced.
 * Everything blocking runs in background tasks with the IDE's own
 * progress, and every path out of a task ends it (AGENTS.md).
 */
final class CleanupMergedTasksAction extends DumbAwareAction {

    private static final Logger LOG = System.getLogger(CleanupMergedTasksAction.class.getName());

    /** Bounded waits: the plan gathers one gh listing; the removal is delete-scale. */
    private static final long PLAN_TIMEOUT_SECONDS = 120;
    private static final long CLOSE_TIMEOUT_SECONDS = 600;

    CleanupMergedTasksAction() {
        super("Clean Up Merged Tasks…",
                "Mark every task whose pull request has merged but that is not done as done,"
                        + " and drop its worktree and dd/ branch; also drop orphan merged"
                        + " worktrees and branches",
                AllIcons.Actions.Checked);
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        TaskActions.present(e, e.getData(TaskTreePanel.SELECTED_PROJECT) != null
                && e.getData(TaskTreePanel.SELECTED_PROJECT_ROOT) != null);
    }

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        var selected = e.getData(TaskTreePanel.SELECTED_PROJECT);
        Path root = e.getData(TaskTreePanel.SELECTED_PROJECT_ROOT);
        if (project == null || selected == null || root == null) {
            return;
        }
        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Finding merged tasks…", true) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                indicator.setText("Looking for merged-but-not-done tasks");
                MergedTaskCleanup.Plan plan;
                try (WorktreeService worktrees = new WorktreeService()) {
                    plan = cleanup(project, worktrees).plan(selected.id(), root)
                            .get(PLAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException interrupt) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception failure) {
                    LOG.log(Level.WARNING, "Could not look for merged tasks under " + root, failure);
                    report(project, "Could not look for merged tasks: "
                            + WorktreeErrors.visibleMessage(failure));
                    return;
                }
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (plan.isEmpty()) {
                        Messages.showInfoMessage(project,
                                "Nothing to clean: every task's work is either still unmerged or already"
                                        + " done, and no merged dd/ worktree or branch is left over.",
                                "Drydock");
                        return;
                    }
                    MergedTaskCleanupDialog dialog = new MergedTaskCleanupDialog(project, plan);
                    if (!dialog.showAndGet()) {
                        return;
                    }
                    execute(project, root, dialog,
                            new MergedTaskCleanup.Plan(dialog.selectedUnits(), dialog.selectedOrphans()));
                }, ModalityState.nonModal(), project.getDisposed());
            }
        });
    }

    /** The confirmed pass: each selected item's outcome is collected, never silently skipped. */
    private void execute(Project project, Path root, MergedTaskCleanupDialog dialog,
                         MergedTaskCleanup.Plan selection) {
        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Cleaning up merged tasks…", true) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                List<MergedTaskCleanup.Step> steps;
                try (WorktreeService worktrees = new WorktreeService()) {
                    MergedTaskCleanup cleanup = cleanup(project, worktrees);
                    steps = cleanup.close(root, selection.units(), selection.orphans(),
                            dialog.removeWorktrees(), dialog.deleteBranches())
                            .get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException interrupt) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception failure) {
                    LOG.log(Level.WARNING, "The merged-task cleanup under " + root + " failed", failure);
                    report(project, "The merged-task cleanup failed: " + WorktreeErrors.visibleMessage(failure));
                    return;
                }
                report(project, summarize(steps));
            }
        });
    }

    /** One cleanup over the service and the project's session catalog; the worktree seam adapts the service. */
    private static MergedTaskCleanup cleanup(Project project, WorktreeService worktrees) {
        DelayedTaskService tasks = DrydockPluginService.getInstance().taskService();
        var sessionService = DrydockStartupActivity.sessions(project);
        return new MergedTaskCleanup(tasks, new MergedTaskCleanup.Worktrees() {
            @Override
            public CompletableFuture<List<WorktreeService.Worktree>> list(Path repositoryRoot) {
                return worktrees.list(repositoryRoot);
            }

            @Override
            public CompletableFuture<Void> remove(Path repositoryRoot, Path worktree, Optional<String> branch) {
                return worktrees.remove(repositoryRoot, worktree, branch);
            }
        }, (sessionId, number) -> {
            // The persisted MERGED state every later reader of the catalog
            // trusts; recording is a no-op when the state already says merged.
            sessionService.recordPullRequestMerged(ManagedSessionId.of(sessionId), number);
        });
    }

    /** The report line: how many closed and dropped, and every kept item with its reason. */
    private static String summarize(List<MergedTaskCleanup.Step> steps) {
        long committed = steps.stream().filter(MergedTaskCleanup.Step::committed).count();
        StringBuilder text = new StringBuilder("Closed and dropped " + committed + " of " + steps.size()
                + " selected item(s).");
        for (MergedTaskCleanup.Step step : steps) {
            if (!step.committed()) {
                text.append("\nKept ").append(step.what()).append(": ").append(step.detail());
            }
        }
        return text.toString();
    }

    private static void report(Project project, String message) {
        ApplicationManager.getApplication().invokeLater(
                () -> Messages.showInfoMessage(project, message, "Drydock"),
                ModalityState.nonModal(), project.getDisposed());
    }
}
