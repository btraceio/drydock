package app.drydock.intellij.tasks;

import app.drydock.intellij.delayedtasks.DelayedTaskActions;
import app.drydock.intellij.tasks.InboxModel.Item;
import app.drydock.intellij.tasks.InboxModel.TaskItem;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DataSink;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;

/** Captures the Inbox's explicit task rows for the bulk mirror actions, never expanding sessions or headers. */
final class TaskMirrorSelection {
    private TaskMirrorSelection() {
    }

    static void publish(DataSink sink, List<Item> items) {
        var tasks = items.stream().filter(TaskItem.class::isInstance).map(TaskItem.class::cast)
                .map(TaskItem::row).toList();
        // A bulk selection is at least two explicit task rows; ordinary single-task
        // selection -- even with headers selected alongside -- keeps the existing data key.
        if (tasks.size() < 2) return;
        sink.set(DelayedTaskActions.MIRROR_SELECTION, tasks);
    }

    /**
     * A published bulk selection (at least two explicit task rows) replaces the whole menu
     * with the bulk mirror actions, whether or not the lead row is a task, so the menu
     * shape always agrees with the rows the actions operate on. Without one, a plain task
     * lead keeps its ordinary single-task menu.
     */
    static @Nullable AnAction[] menu(AnActionEvent event, AnAction[] actions) {
        if (event.getData(DelayedTaskActions.MIRROR_SELECTION) == null) return null;
        return Arrays.stream(actions).filter(DelayedTaskActions.MirrorAction.class::isInstance)
                .toArray(AnAction[]::new);
    }
}
