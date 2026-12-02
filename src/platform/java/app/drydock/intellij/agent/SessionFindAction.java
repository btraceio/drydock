package app.drydock.intellij.agent;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.terminal.JBTerminalWidget;
import com.jediterm.terminal.ui.TerminalAction;
import com.jediterm.terminal.ui.TerminalActionPresentation;
import org.jetbrains.annotations.NotNull;

import javax.swing.KeyStroke;
import java.awt.Component;
import java.awt.event.KeyEvent;
import java.util.Objects;
import java.util.Optional;

/**
 * Find Text in Session: opens the terminal's own find bar over the focused
 * session console's output. Registered into {@code Drydock.SessionHost.Toolbar}
 * and, being an ordinary registered action, a Find Action entry; it carries no
 * default shortcut.
 *
 * <p>The bar is not built here. The widget's built-in Find terminal action
 * ({@code JediTermWidget.getActions()}, keyed from the {@code Terminal.Find}
 * keymap entry) already owns one: it creates the search component, mounts it
 * over the terminal, and drives the search, match highlighting and scrolling.
 * This action only fires that same action with a synthetic key event, so the
 * console keeps exactly one search implementation. Matching is plain text
 * with a match-case toggle; the terminal engine behind the bar has no regex
 * support and nothing here pretends otherwise.</p>
 *
 * <p>{@code update} is memory-only on the EDT; a disabled action explains
 * itself in its description. The target is the focused pane's live console:
 * a stopped session's console sits under the dimming layer that swallows
 * keys, so a bar over it could be shown but never typed into.</p>
 */
public final class SessionFindAction extends DumbAwareAction {

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.EDT;
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        Presentation presentation = e.getPresentation();
        Project project = e.getProject();
        if (project == null || project.isDisposed()) {
            presentation.setEnabledAndVisible(false);
            return;
        }
        presentation.setVisible(true);
        Optional<JBTerminalWidget> target = searchTarget(project);
        presentation.setEnabled(target.isPresent());
        presentation.setDescription(target.isPresent()
                ? "Find text in this session's output"
                : "No focused session console to search");
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        searchTarget(e.getProject()).ifPresent(SessionFindAction::showFindBar);
    }

    private static Optional<JBTerminalWidget> searchTarget(Project project) {
        if (project == null || project.isDisposed()) {
            return Optional.empty();
        }
        return SessionHostController.getInstance(project)
                .focusedPane()
                .flatMap(SessionPane::searchTarget);
    }

    /**
     * Fires the widget's built-in Find terminal action. The action is picked
     * by name, not by position in the action list or a hardcoded keystroke:
     * both the widget's action and the presentation resolved here take their
     * name from the same settings-provider call
     * ({@code getFindActionPresentation}), and that name is stable. The
     * keystrokes are deliberately not compared — they follow the
     * {@code Terminal.Find} keymap entry, and a keymap edit can leave the
     * widget's action and the fresh presentation disagreeing, which would
     * make the match silently miss. The fired key event itself is ignored by
     * the action's handler, which only opens the bar.
     */
    private static void showFindBar(JBTerminalWidget widget) {
        Objects.requireNonNull(widget, "widget");
        TerminalActionPresentation find =
                widget.getSettingsProvider().getFindActionPresentation();
        for (TerminalAction action : widget.getActions()) {
            if (!find.getName().equals(action.getName())) {
                continue;
            }
            action.actionPerformed(syntheticFindEvent(widget, find));
            return;
        }
    }

    private static KeyEvent syntheticFindEvent(JBTerminalWidget widget,
                                               TerminalActionPresentation find) {
        Component panel = widget.getTerminalPanel();
        KeyStroke stroke = find.getKeyStrokes().isEmpty()
                ? KeyStroke.getKeyStroke(KeyEvent.VK_F, 0)
                : find.getKeyStrokes().get(0);
        return new KeyEvent(panel, KeyEvent.KEY_PRESSED, System.currentTimeMillis(),
                stroke.getModifiers(), stroke.getKeyCode(), KeyEvent.CHAR_UNDEFINED,
                KeyEvent.KEY_LOCATION_STANDARD);
    }
}
