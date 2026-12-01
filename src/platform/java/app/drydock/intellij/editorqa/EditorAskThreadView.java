package app.drydock.intellij.editorqa;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.FontMetrics;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.datatransfer.StringSelection;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.Timer;
import javax.swing.JViewport;
import javax.swing.Scrollable;
import javax.swing.SwingConstants;
import javax.swing.text.DefaultCaret;
import javax.swing.text.View;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.impl.ActionButton;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.ui.JBMenuItem;
import com.intellij.openapi.ui.JBPopupMenu;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBTextArea;
import com.intellij.util.ui.JBFont;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import com.intellij.util.ui.accessibility.AccessibleAnnouncerUtil;
import org.jetbrains.annotations.NotNull;

/** A width-tracking vertical thread: selectable plain text, with a distinct surface per speaker. */
final class EditorAskThreadView extends JPanel implements Scrollable {
    /** Turns one transcript shows; older turns stay in the history, out of the inline view. */
    static final int LIMIT = 160;
    private static final int PREFERRED_WIDTH = 350;
    private static final int SIDE_PAD = 3;
    private static final int REPLY_INDENT = 18;
    private static final int ACCENT_WIDTH = 3;
    private static final int CARD_PAD = 9;
    private static final Color QUESTION = JBColor.namedColor("List.selectionInactiveBackground",
            new JBColor(0xEDF1F7, 0x343B47));
    private static final Color ANSWER = JBColor.namedColor("EditorPane.background", JBColor.background());
    private static final Color QUESTION_ACCENT = JBColor.namedColor("Component.focusedBorderColor", JBColor.border());
    private static final Color ANSWER_ACCENT = JBColor.namedColor("Component.borderColor", JBColor.border());
    private static final Color SPEAKER = JBColor.foreground();

    /** The per-message copy action's name. */
    static final String COPY_MESSAGE = "Copy Message";
    /** What the per-message copy button does, as its description and tooltip. */
    static final String COPY_MESSAGE_TOOLTIP = "Copy the whole message";
    /** The per-message copy button's accessible name. */
    static final String COPY_MESSAGE_ACCESSIBLE = "Copy message";
    /** The transient acknowledgment a one-click copy shows and announces. */
    static final String COPIED = "Copied";
    /** The acknowledgment label's accessible name. */
    static final String COPIED_ACKNOWLEDGMENT = "Copied acknowledgment";
    /** The message text's right-click Copy item. */
    static final String COPY = "Copy";
    /** The message text's right-click Select All item. */
    static final String SELECT_ALL = "Select All";

    private int measuredWidth;

    EditorAskThreadView() {
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setBorder(JBUI.Borders.empty(2, SIDE_PAD));
        getAccessibleContext().setAccessibleName("Question and answer thread");
    }

    void append(String question, String response, boolean answered) {
        JPanel turn = new JPanel();
        turn.setLayout(new BoxLayout(turn, BoxLayout.Y_AXIS));
        turn.setOpaque(false);
        turn.setAlignmentX(LEFT_ALIGNMENT);
        turn.setBorder(JBUI.Borders.emptyBottom(8));
        turn.add(message("You", question, false));
        turn.add(message(answered ? "Agent" : "Status", response, true));
        if (getComponentCount() == LIMIT) {
            remove(0);
        }
        add(turn);
        revalidate();
        repaint();
    }

    private JPanel message(String speaker, String text, boolean reply) {
        Color accent = reply ? ANSWER_ACCENT : QUESTION_ACCENT;
        JBTextArea body = new JBTextArea(text) {
            @Override
            public Dimension getPreferredSize() {
                int width = threadWidth() - (2 * JBUI.scale(SIDE_PAD) + JBUI.scale(ACCENT_WIDTH)
                        + 2 * JBUI.scale(CARD_PAD) + (reply ? JBUI.scale(REPLY_INDENT) : 0));
                View view = getUI().getRootView(this);
                view.setSize(Math.max(JBUI.scale(45), width), Integer.MAX_VALUE);
                return new Dimension(1, (int) Math.ceil(view.getPreferredSpan(View.Y_AXIS)));
            }

            @Override
            public void scrollRectToVisible(Rectangle rectangle) {
                // Aligning a message's caret during construction must not move the shared viewport.
                // A user selecting text in a focused message still gets normal keyboard scrolling.
                if (isFocusOwner()) {
                    super.scrollRectToVisible(rectangle);
                }
            }
        };
        body.setFont(JBFont.regular());
        body.setForeground(JBColor.foreground());
        body.setBorder(JBUI.Borders.empty());
        body.setMargin(JBUI.emptyInsets());
        body.setEditable(false);
        // The caret exists so text can be selected and copied. It must not scroll a restored thread
        // to the end of this message when Swing installs the component or synchronizes the document.
        if (body.getCaret() instanceof DefaultCaret caret) {
            caret.setUpdatePolicy(DefaultCaret.NEVER_UPDATE);
        }
        body.setCaretPosition(0);
        body.setOpaque(false);
        body.setLineWrap(true);
        body.setWrapStyleWord(true);
        body.getAccessibleContext().setAccessibleName(speaker + " message");
        installCopyPopup(body);
        JPanel card = new JPanel(new BorderLayout(0, JBUI.scale(4)));
        card.setBackground(reply ? ANSWER : QUESTION);
        card.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, JBUI.scale(ACCENT_WIDTH), 0, 0, accent),
                JBUI.Borders.empty(6, CARD_PAD)));
        card.add(messageHeading(speaker, text), BorderLayout.NORTH);
        card.add(body, BorderLayout.CENTER);
        JPanel row = new JPanel(new BorderLayout());
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setBorder(JBUI.Borders.empty(0, reply ? REPLY_INDENT : 0, 5, 0));
        row.add(card, BorderLayout.CENTER);
        return row;
    }

    /** How long the "Copied" acknowledgment stays shown after a one-click copy. */
    static final int COPIED_MILLIS = 800;

    /** The speaker's name with a one-click copy of the whole message beside it. */
    private JPanel messageHeading(String speaker, String text) {
        JLabel heading = new JLabel(speaker);
        heading.setFont(JBFont.medium().asBold());
        heading.setForeground(SPEAKER);
        JPanel row = new JPanel(new BorderLayout(JBUI.scale(4), 0));
        row.setOpaque(false);
        row.add(heading, BorderLayout.CENTER);
        row.add(copyButton(text), BorderLayout.LINE_END);
        return row;
    }

    /**
     * The copy button with a transient "Copied" acknowledgment left of it. The acknowledgment's slot
     * is always laid out at the width of its text, so showing or clearing it never moves the heading.
     */
    private static JComponent copyButton(String text) {
        JLabel feedback = new JLabel("") {
            @Override
            public Dimension getPreferredSize() {
                Insets insets = getInsets();
                FontMetrics metrics = getFontMetrics(getFont());
                return new Dimension(metrics.stringWidth(COPIED) + insets.left + insets.right,
                        metrics.getHeight() + insets.top + insets.bottom);
            }

            @Override
            public Dimension getMinimumSize() {
                return getPreferredSize();
            }
        };
        feedback.setFont(JBFont.medium());
        feedback.setForeground(UIUtil.getContextHelpForeground());
        feedback.getAccessibleContext().setAccessibleName(COPIED_ACKNOWLEDGMENT);
        Timer clear = new Timer(COPIED_MILLIS, e -> feedback.setText(""));
        clear.setRepeats(false);
        var action = new DumbAwareAction(COPY_MESSAGE, COPY_MESSAGE_TOOLTIP, AllIcons.Actions.Copy) {
            @Override public void actionPerformed(@NotNull AnActionEvent e) {
                copyText(text);
                feedback.setText(COPIED);
                // A label that only changes its text is silent to screen readers; say it aloud.
                if (AccessibleAnnouncerUtil.isAnnouncingAvailable()) {
                    AccessibleAnnouncerUtil.announce(feedback, COPIED, false);
                }
                clear.restart();
            }
        };
        var button = new ActionButton(action, action.getTemplatePresentation().clone(), "Drydock.AskAgent",
                () -> ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE);
        button.setFocusable(true);
        button.setToolTipText(COPY_MESSAGE_TOOLTIP);
        button.getAccessibleContext().setAccessibleName(COPY_MESSAGE_ACCESSIBLE);
        JPanel slot = new JPanel(new FlowLayout(FlowLayout.TRAILING, JBUI.scale(2), 0));
        slot.setOpaque(false);
        slot.add(feedback);
        slot.add(button);
        return slot;
    }

    /** A right-click menu on the message text: Copy honors the selection, Select All selects first. */
    private static void installCopyPopup(JBTextArea body) {
        JBPopupMenu popup = new JBPopupMenu();
        popup.setLightWeightPopupEnabled(false);
        JBMenuItem copy = new JBMenuItem(COPY, AllIcons.Actions.Copy);
        copy.addActionListener(e -> {
            String selected = body.getSelectedText();
            copyText(selected != null ? selected : body.getText());
        });
        popup.add(copy);
        JBMenuItem all = new JBMenuItem(SELECT_ALL);
        all.addActionListener(e -> body.selectAll());
        popup.add(all);
        body.setComponentPopupMenu(popup);
    }

    private static void copyText(String text) {
        CopyPasteManager.getInstance().setContents(new StringSelection(text));
    }

    private int threadWidth() {
        return getParent() instanceof JViewport viewport && viewport.getWidth() > 0
                ? viewport.getWidth() : JBUI.scale(PREFERRED_WIDTH);
    }

    /** BoxLayout caches children's preferred heights; a width change invalidates their wrapping measurements. */
    boolean viewportChanged() {
        int width = threadWidth();
        if (width == measuredWidth) {
            return false;
        }
        measuredWidth = width;
        for (Component turn : getComponents()) {
            turn.invalidate();
        }
        revalidate();
        return true;
    }

    @Override
    public Dimension getPreferredScrollableViewportSize() {
        return JBUI.size(PREFERRED_WIDTH, 185);
    }

    @Override
    public boolean getScrollableTracksViewportWidth() {
        return true;
    }

    @Override
    public boolean getScrollableTracksViewportHeight() {
        return false;
    }

    @Override
    public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) {
        return JBUI.scale(orientation == SwingConstants.VERTICAL ? 18 : 12);
    }

    @Override
    public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
        return Math.max(getScrollableUnitIncrement(visible, orientation, direction),
                (orientation == SwingConstants.VERTICAL ? visible.height : visible.width) - JBUI.scale(18));
    }
}
