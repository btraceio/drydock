package app.drydock.intellij.tasks;

import app.drydock.intellij.ui.PluginVersion;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.JComponent;
import java.util.List;

/**
 * The Drydock tool window: a task-centric view of the IDE, next to the
 * Project view's project/branch-centric one. Same content in every window.
 */
public final class DrydockToolWindowFactory implements ToolWindowFactory, DumbAware {

    static final String TOOL_WINDOW_ID = "Drydock";

    /** The action id of the All Sessions picker added by the session host wave. */
    static final String ALL_SESSIONS = "Drydock.AllSessions";

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        TaskTreePanel panel = new TaskTreePanel(project);
        Content content = ContentFactory.getInstance().createContent(panel, "", false);
        Disposer.register(content, panel);
        panel.footer(footer());
        toolWindow.getContentManager().addContent(content);
        toolWindow.setTitleActions(titleActions());
    }

    /**
     * The running plugin's version in a thin footer, or null when it cannot
     * be resolved. Mounted inside {@link TaskTreePanel}, never around it: the
     * panel stays the content root, so actions and lookups that resolve it
     * from the content (FocusProjectAction, UiDataProvider) keep finding it.
     */
    private static @Nullable JComponent footer() {
        String version = PluginVersion.current();
        if (version.isEmpty()) {
            return null;
        }
        JBLabel label = new JBLabel("Drydock " + version, UIUtil.ComponentStyle.SMALL);
        label.setForeground(UIUtil.getContextHelpForeground());
        label.setBorder(JBUI.Borders.empty(2, 10));
        return label;
    }

    /** The title bar's actions: the registered All Sessions… entry, so Find Action and the title share it. */
    static List<AnAction> titleActions() {
        AnAction allSessions = ActionManager.getInstance().getAction(ALL_SESSIONS);
        return allSessions == null ? List.of() : List.of(allSessions);
    }
}
