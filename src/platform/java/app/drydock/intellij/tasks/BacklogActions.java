package app.drydock.intellij.tasks;

import app.drydock.intellij.tasks.BacklogService.Scope;
import app.drydock.intellij.tasks.TaskNode.GitHubNode;
import app.drydock.intellij.tasks.TaskNode.JiraGroupRow;
import app.drydock.projects.SharedProject;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.DumbAwareAction;
import org.jetbrains.annotations.NotNull;

import javax.swing.Icon;
import java.nio.file.Path;
import java.util.Map;

final class BacklogActions {
    private BacklogActions() { }

    static Map<TaskMenu.Item, AnAction> actions() {
        return Map.of(TaskMenu.Item.PROCESS_BACKLOG, new BacklogAction("Process backlog…",
                        "Implement triaged issues in parallel", AllIcons.Actions.Execute, false),
                TaskMenu.Item.CANCEL_BACKLOG, new BacklogAction("Cancel backlog processing",
                        "Stop launching queued issues without stopping existing sessions", AllIcons.Actions.Suspend, true));
    }

    private record Target(SharedProject project, Path root, JiraGroup group) {
        Scope scope() { return new Scope(project.id(), group == null ? null : group.id()); }
    }

    private static Target target(AnActionEvent e) {
        SharedProject shared = e.getData(TaskTreePanel.SELECTED_PROJECT);
        Path root = e.getData(TaskTreePanel.SELECTED_PROJECT_ROOT);
        if (e.getProject() == null || shared == null || shared.isRemote() || root == null) return null;
        return switch (e.getData(TaskTreePanel.SELECTED_NODE)) {
            case GitHubNode ignored -> new Target(shared, root, null);
            case JiraGroupRow jira -> new Target(shared, root, jira.group());
            case null, default -> null;
        };
    }

    private static final class BacklogAction extends DumbAwareAction {
        private final boolean cancel;

        BacklogAction(String label, String description, Icon icon, boolean cancel) {
            super(label, description, icon);
            this.cancel = cancel;
        }

        @Override public @NotNull ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.EDT; }

        @Override public void update(@NotNull AnActionEvent e) {
            Target target = target(e);
            TaskActions.present(e, target != null && BacklogService.getInstance().active(target.scope()) == cancel);
        }

        @Override public void actionPerformed(@NotNull AnActionEvent e) {
            Target target = target(e);
            if (target == null) return;
            BacklogService service = BacklogService.getInstance();
            if (cancel) service.cancel(target.scope());
            else service.start(e.getProject(), target.project(), target.root(), target.group());
        }
    }
}
