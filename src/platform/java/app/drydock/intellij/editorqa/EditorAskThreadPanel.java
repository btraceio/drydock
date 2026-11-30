package app.drydock.intellij.editorqa;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Point;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.util.List;
import java.util.function.BooleanSupplier;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingUtilities;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CustomShortcutSet;
import com.intellij.openapi.actionSystem.impl.ActionButton;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.wm.IdeFocusManager;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBFont;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;

import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.editorqa.EditorAskRecord.TextRange;

/** The same width-aware shell for an active thread and a restored exchange. EDT. */
final class EditorAskThreadPanel extends JPanel {
    private static final int SCROLL_LIMIT = 328;
    private static final Color OUTLINE = JBColor.namedColor("Component.borderColor", JBColor.border());
    private static final Color SURFACE = JBColor.namedColor("Panel.background", JBColor.background());
    static final String COLLAPSE = "Collapse Ask Agent to the gutter";
    static final KeyStroke COLLAPSE_SHORTCUT = KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0);

    private final EditorAskThreadView transcript = new EditorAskThreadView();
    private final JBScrollPane scroll = new JBScrollPane(transcript) {
        @Override
        public Dimension getPreferredSize() {
            Dimension viewport = transcript.getPreferredScrollableViewportSize();
            return new Dimension(viewport.width, Math.min(transcript.getPreferredSize().height, JBUI.scale(SCROLL_LIMIT)));
        }
    };
    private final JPanel surface = new JPanel(new BorderLayout(0, JBUI.scale(8)));
    private final JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, JBUI.scale(5), 0));
    private final ActionButton hide;
    private final DumbAwareAction collapseAction;
    private Runnable resize = () -> { };
    private int lastHeight = -1;
    private boolean resizePosted;
    private boolean disposed;

    EditorAskThreadPanel(String heading, Runnable collapse) {
        super(new BorderLayout());
        // The inlay host controls its root component. Keep the visible surface on a child we own.
        setOpaque(false);
        setBorder(JBUI.Borders.empty(4, 2));
        surface.setOpaque(true);
        surface.setBackground(SURFACE);
        surface.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(OUTLINE, JBUI.scale(1), true), JBUI.Borders.empty(8, 10)));
        JLabel title = label(heading);
        title.setFont(JBFont.regular().asBold());
        title.setToolTipText(tooltip(heading));
        collapseAction = new DumbAwareAction(COLLAPSE, COLLAPSE, AllIcons.General.CollapseComponent) {
            @Override public void actionPerformed(@NotNull AnActionEvent e) { collapse.run(); }
        };
        collapseAction.registerCustomShortcutSet(new CustomShortcutSet(COLLAPSE_SHORTCUT), this);
        hide = new ActionButton(collapseAction, collapseAction.getTemplatePresentation().clone(), "Drydock.AskAgent",
                () -> ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE);
        hide.setFocusable(true);
        hide.setToolTipText(COLLAPSE + " (Esc)");
        hide.getAccessibleContext().setAccessibleName(COLLAPSE);
        getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(COLLAPSE_SHORTCUT, "drydock.ask.collapse");
        getActionMap().put("drydock.ask.collapse", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { collapse.run(); }
        });
        JLabel shortcut = label("Esc");
        shortcut.setFont(JBFont.medium());
        shortcut.setToolTipText(COLLAPSE);
        JPanel disclosure = new JPanel(new BorderLayout(JBUI.scale(2), 0));
        disclosure.setOpaque(false);
        disclosure.add(hide, BorderLayout.LINE_START);
        disclosure.add(shortcut, BorderLayout.CENTER);
        JPanel header = new JPanel(new BorderLayout(JBUI.scale(8), 0));
        header.setOpaque(false);
        header.add(disclosure, BorderLayout.LINE_START);
        header.add(title, BorderLayout.CENTER);
        surface.add(header, BorderLayout.NORTH);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(JBUI.Borders.empty());
        scroll.getViewport().setOpaque(false);
        scroll.setOpaque(false);
        scroll.setVisible(false);
        scroll.getViewport().addChangeListener(e -> {
            if (transcript.viewportChanged()) {
                layoutChanged();
            }
        });
        surface.add(scroll, BorderLayout.CENTER);
        actions.setOpaque(false);
        add(surface, BorderLayout.CENTER);
    }

    static String heading(String file, TextRange range, EditorAskDiffOrigin side) {
        int last = range.endColumn() == 0 && range.endLine() > range.startLine() ? range.endLine() - 1 : range.endLine();
        return heading(file, range.startLine(), last, side);
    }

    /** {@code side} is the revision of a review selection, null for an ordinary source file. */
    static String heading(String file, int firstLine, int lastLine, EditorAskDiffOrigin side) {
        return "Ask Agent · " + file + ":" + (firstLine + 1)
                + (lastLine > firstLine ? "–" + (lastLine + 1) : "") + sideLabel(side);
    }

    /** The one rendering of a review side in a heading; empty for an ordinary source file. */
    static String sideLabel(EditorAskDiffOrigin side) {
        return side == null ? "" : " · " + side.wireName() + " side";
    }

    /**
     * The heading as tooltip text that is always literal: a heading names a
     * repository-controlled file, and tooltips may render HTML, so the text
     * is escaped into an explicit HTML tooltip rather than passed through.
     */
    static String tooltip(String heading) {
        return "<html>" + StringUtil.escapeXmlEntities(heading) + "</html>";
    }

    static JLabel label(String text) {
        JLabel label = new JLabel();
        label.putClientProperty("html.disable", Boolean.TRUE);
        label.setText(text);
        return label;
    }

    void footer(JComponent footer) {
        surface.add(footer, BorderLayout.SOUTH);
    }

    void actions(JComponent... components) {
        for (JComponent component : components) {
            actions.add(component);
        }
        footer(actions);
    }

    void replace(List<EditorAskRecord> records) {
        int oldY = scroll.getViewport().getViewPosition().y;
        transcript.removeAll();
        for (var record : records.subList(Math.max(0, records.size() - EditorAskThreadView.LIMIT), records.size())) {
            String fallback = record.isSettled() ? EditorAskUiModel.labelFor(record, record.failureReason())
                    : "Waiting for the agent's answer…";
            addMessage(record, fallback);
        }
        scroll.setVisible(!records.isEmpty());
        layoutChanged();
        if (oldY > 0) {
            SwingUtilities.invokeLater(() -> {
                if (!disposed && scroll.getViewport().getViewPosition().y == 0) {
                    var extent = scroll.getViewport().getExtentSize();
                    int max = Math.max(0, transcript.getHeight() - extent.height);
                    scroll.getViewport().setViewPosition(new Point(0, Math.min(oldY, max)));
                }
            });
        }
    }

    void append(EditorAskRecord record, String fallback, boolean followTail) {
        var bar = scroll.getVerticalScrollBar();
        int oldY = scroll.getViewport().getViewPosition().y;
        boolean wasScrollable = scroll.isVisible() && bar.getMaximum() > bar.getVisibleAmount();
        boolean tail = wasScrollable && bar.getValue() + bar.getVisibleAmount() >= bar.getMaximum() - JBUI.scale(8);
        addMessage(record, fallback);
        scroll.setVisible(true);
        layoutChanged();
        if (followTail && tail && oldY > 0) {
            SwingUtilities.invokeLater(() -> {
                if (!disposed && scroll.getViewport().getViewPosition().y == oldY) {
                    bar.setValue(bar.getMaximum());
                }
            });
        }
    }

    private void addMessage(EditorAskRecord record, String fallback) {
        transcript.append(record.question(), record.answer() == null ? fallback : record.answer(), record.answer() != null);
    }

    /** A gutter reveal puts focus inside the thread, so Esc can collapse it again immediately. */
    void focusCollapse() {
        focusWhenReady(hide, () -> !disposed);
    }

    /** Popup dismissal and gutter clicks may still be settling the editor's focus. */
    static void focusWhenReady(JComponent component, BooleanSupplier active) {
        SwingUtilities.invokeLater(() -> {
            if (!active.getAsBoolean() || !component.isShowing()) {
                return;
            }
            IdeFocusManager focus = IdeFocusManager.findInstanceByComponent(component);
            focus.doWhenFocusSettlesDown(() -> {
                if (active.getAsBoolean() && component.isShowing()) {
                    focus.requestFocus(component, true);
                }
            });
        });
    }

    void resizeWith(Runnable resize) {
        this.resize = resize;
        lastHeight = getPreferredSize().height;
    }

    private void layoutChanged() {
        revalidate();
        repaint();
        if (disposed || resizePosted) {
            return;
        }
        resizePosted = true;
        SwingUtilities.invokeLater(() -> {
            resizePosted = false;
            int height = getPreferredSize().height;
            if (!disposed && height != lastHeight) {
                lastHeight = height;
                resize.run();
            }
        });
    }

    void dispose() {
        disposed = true;
        collapseAction.unregisterCustomShortcutSet(this);
    }
}
