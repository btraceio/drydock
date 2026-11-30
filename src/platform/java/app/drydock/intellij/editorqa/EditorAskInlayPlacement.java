package app.drydock.intellij.editorqa;

import java.awt.KeyboardFocusManager;

import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.SwingUtilities;

import com.intellij.collaboration.ui.codereview.editor.EditorComponentInlaysUtilKt;
import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.editor.Inlay;
import com.intellij.openapi.editor.colors.EditorColors;
import com.intellij.openapi.editor.ex.EditorEx;
import com.intellij.openapi.editor.markup.GutterIconRenderer;
import com.intellij.openapi.editor.markup.HighlighterLayer;
import com.intellij.openapi.editor.markup.HighlighterTargetArea;
import com.intellij.openapi.editor.markup.RangeHighlighter;
import com.intellij.openapi.project.DumbAwareAction;
import org.jetbrains.annotations.NotNull;

/** One mounted item owns either a block inlay or a gutter marker, never both. EDT. */
final class EditorAskInlayPlacement {
    private final EditorEx editor;
    private Inlay<?> block;
    private JComponent panel;
    private RangeHighlighter gutter;
    private RangeHighlighter selection;

    EditorAskInlayPlacement(EditorEx editor) {
        this.editor = editor;
    }

    boolean expand(int line, JComponent component, int start, int end) {
        if (editor.isDisposed() || start < 0 || end <= start || end > editor.getDocument().getTextLength()) {
            return false;
        }
        Inlay<?> next = EditorComponentInlaysUtilKt.insertComponentAfter(editor, line, component, 0, unused -> null);
        if (next == null) {
            return false;
        }
        clear();
        block = next;
        panel = component;
        // Use this editor's native highlighted-text scheme without replacing its real selection.
        // Put it just below the selection layer so an actively selected range still reads normally.
        try {
            selection = editor.getMarkupModel().addRangeHighlighter(EditorColors.SEARCH_RESULT_ATTRIBUTES,
                    start, end, HighlighterLayer.SELECTION - 1, HighlighterTargetArea.EXACT_RANGE);
            return true;
        } catch (RuntimeException e) {
            clear();
            throw e;
        }
    }

    boolean collapse(int line, Runnable expand) {
        if (editor.isDisposed()) {
            return false;
        }
        RangeHighlighter marker = editor.getMarkupModel().addLineHighlighter(line, HighlighterLayer.ADDITIONAL_SYNTAX,
                null);
        marker.setGutterIconRenderer(new Reopen(expand));
        var focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        boolean returnFocus = focus != null && panel != null && SwingUtilities.isDescendingFrom(focus, panel);
        clear();
        gutter = marker;
        if (returnFocus) {
            SwingUtilities.invokeLater(() -> {
                if (gutter == marker && !editor.isDisposed()) {
                    editor.getContentComponent().requestFocusInWindow();
                }
            });
        }
        return true;
    }

    boolean owns(Inlay<?> removed) {
        return block == removed;
    }

    boolean expanded() {
        return block != null && block.isValid();
    }

    void updateSize() {
        if (expanded()) {
            block.update();
        }
    }

    void clear() {
        Inlay<?> ending = block;
        block = null; // clear before disposal so its removal listener can distinguish a deliberate hide
        panel = null;
        if (ending != null && ending.isValid()) {
            ending.dispose();
        }
        remove(gutter);
        gutter = null;
        remove(selection);
        selection = null;
    }

    private void remove(RangeHighlighter mark) {
        if (mark != null && mark.isValid() && !editor.isDisposed()) {
            editor.getMarkupModel().removeHighlighter(mark);
        }
    }

    private static final class Reopen extends GutterIconRenderer {
        private final Runnable show;

        Reopen(Runnable show) {
            this.show = show;
        }

        @Override public @NotNull Icon getIcon() { return AllIcons.General.Balloon; }
        @Override public String getTooltipText() { return "Show Ask Agent thread"; }
        @Override public boolean isNavigateAction() { return true; }
        @Override public AnAction getClickAction() {
            return new DumbAwareAction("Show Ask Agent Thread") {
                @Override public void actionPerformed(@NotNull AnActionEvent e) { show.run(); }
            };
        }
        @Override public boolean equals(Object other) { return other == this; }
        @Override public int hashCode() { return System.identityHashCode(this); }
    }
}
