package app.drydock.intellij.review;

import app.drydock.review.DiffSelection;
import app.drydock.review.Severity;
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI;
import com.intellij.ui.JBColor;
import com.intellij.ui.RoundedLineBorder;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.panels.VerticalLayout;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import com.intellij.util.ui.WrapLayout;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.KeyStroke;
import javax.swing.ScrollPaneConstants;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.FlowLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * The reviewer's new comment, written where it will sit: a bubble under the
 * last line of the selected range, in the diff itself, like a finding's card
 * and the Ask Agent thread. It names the lines, takes the severity and the
 * text, and Add Comment stores it; the stored comment then shows in the same
 * place as a finding card with its thread. In a pull request review the
 * reviewer picks the lane as they add it: Post to PR (the default button)
 * or Fix in Session. Cancel and Escape close it; Ctrl+Enter or Cmd+Enter
 * submits in the default button's lane.
 *
 * <p>The composer stores nothing itself: {@link Actions#submit} does, off
 * the EDT. The click shows "Saving…" and turns the controls off at once; a
 * refusal or a failure puts them back and says why under the text, and only
 * a stored comment closes the composer. EDT.</p>
 */
final class ReviewCommentComposer extends JPanel {

    static final String SEVERITY = "Severity:";
    static final String HINT = "What should change?";
    static final String ADD = "Add Comment";
    static final String POST = "Post to PR";
    static final String FIX = "Fix in Session";
    static final String SAVING = "Saving…";
    static final String CANCEL = "Cancel";
    /** The bubble's widest, in unscaled px: a comfortable box to type in, not the whole editor's width. */
    static final int MAX_WIDTH = 640;

    /** What the composer asks of the review. */
    interface Actions {
        /**
         * Stores {@code text} (never blank) at the composer's range with
         * {@code severity}, for the pull request when {@code toPr} and for the
         * session otherwise; completes with the refusal to show, empty when
         * the comment is stored.
         */
        CompletableFuture<Optional<String>> submit(String text, Severity severity, boolean toPr);

        /** The composer is done (stored or cancelled): take it out of the diff. EDT. */
        void close();
    }

    private final Actions actions;
    final JBTextArea text = new JBTextArea(4, 20);
    /** The default button: Add Comment, or Post to PR in a pull request review. */
    final JButton add = new JButton(ADD);
    /** Fix in Session, shown in a pull request review only. */
    final JButton fix = new JButton(FIX);
    private final boolean pullRequestReview;
    final JButton cancel = new JButton(CANCEL);
    final JBLabel notice = new JBLabel();
    /** A comment's severity, one chip each; Question until the reviewer picks another. */
    final Map<Severity, JRadioButton> severities = new EnumMap<>(Severity.class);
    private boolean saving;
    private boolean closed;

    /** {@code pullRequestReview}: the review has a pull request to post to, so the reviewer picks the lane. */
    ReviewCommentComposer(DiffSelection.Range range, boolean pullRequestReview, Actions actions) {
        super(new BorderLayout());
        Objects.requireNonNull(range, "range");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.pullRequestReview = pullRequestReview;
        setOpaque(false);

        JPanel labels = new JPanel(new VerticalLayout(JBUI.scale(ReviewTypography.S)));
        labels.setOpaque(false);
        labels.add(ReviewTypography.label(title(range), ReviewTypography.Role.CARD_TITLE));
        note(range).ifPresent(note -> labels.add(ReviewTypography.label(note, ReviewTypography.Role.META)));
        JPanel severityRow = new JPanel(
                new WrapLayout(FlowLayout.LEFT, JBUI.scale(ReviewTypography.S), JBUI.scale(ReviewTypography.XS)));
        severityRow.setOpaque(false);
        severityRow.add(ReviewTypography.label(SEVERITY, ReviewTypography.Role.META));
        ButtonGroup chips = new ButtonGroup();
        for (Severity severity : Severity.values()) {
            JRadioButton chip = new JRadioButton(SeverityPresentation.label(severity), SeverityPresentation.icon(severity));
            chip.setOpaque(false);
            chips.add(chip);
            severities.put(severity, chip);
            severityRow.add(chip);
        }
        severities.get(Severity.QUESTION).setSelected(true);
        labels.add(severityRow);

        ReviewTypography.applyFont(text, ReviewTypography.Role.BODY);
        text.setMargin(JBUI.insets(4, 6));
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.getEmptyText().setText(HINT);
        text.setBackground(UIUtil.getTextFieldBackground());
        JBScrollPane scroll = new JBScrollPane(text);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.getViewport().setBackground(UIUtil.getTextFieldBackground());
        scroll.setBorder(JBUI.Borders.compound(JBUI.Borders.empty(ReviewTypography.M, 0),
                JBUI.Borders.customLine(JBColor.namedColor("Component.borderColor", JBColor.border()), 1)));

        add.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true);
        add.setText(addLabel());
        add.setToolTipText(pullRequestReview
                ? "Post the comment on the pull request when the review is submitted (Ctrl+Enter or Cmd+Enter)"
                : "Store the comment on these lines for the session (Ctrl+Enter or Cmd+Enter)");
        add.addActionListener(e -> submit(pullRequestReview));
        fix.setToolTipText("Hand the comment to the session with the next decisions hand-off;"
                + " it is not posted to the pull request");
        fix.addActionListener(e -> submit(false));
        fix.setVisible(pullRequestReview);
        cancel.addActionListener(e -> close());
        ReviewTypography.apply(notice, ReviewTypography.Role.META);
        notice.setVisible(false);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, JBUI.scale(ReviewTypography.M), 0));
        buttons.setOpaque(false);
        buttons.add(cancel);
        buttons.add(fix);
        buttons.add(add);
        JPanel south = new JPanel(new BorderLayout(JBUI.scale(ReviewTypography.M), 0));
        south.setOpaque(false);
        south.add(notice, BorderLayout.CENTER);
        south.add(buttons, BorderLayout.EAST);

        JPanel bubble = new JPanel(new BorderLayout()) {
            @Override public Dimension getPreferredSize() {
                Dimension natural = super.getPreferredSize();
                // The room inside the composer's own insets (the inlay indents it to
                // its line): measured against the full width, the bubble overran the
                // inlay and its right edge -- the Add button with it -- was cut off.
                Insets insets = ReviewCommentComposer.this.getInsets();
                int room = ReviewCommentComposer.this.getWidth() - insets.left - insets.right;
                int widest = JBUI.scale(MAX_WIDTH);
                return new Dimension(room > 0 ? Math.min(widest, room) : widest, natural.height);
            }
        };
        bubble.setOpaque(false);
        bubble.setBorder(BorderFactory.createCompoundBorder(
                new RoundedLineBorder(JBColor.namedColor("Review.ChatItem.BubblePanel.Border",
                        JBColor.namedColor("EditorTabs.underTabsBorderColor", JBColor.border())), JBUI.scale(10), 1),
                JBUI.Borders.empty(ReviewTypography.M, ReviewTypography.L)));
        bubble.add(labels, BorderLayout.NORTH);
        bubble.add(scroll, BorderLayout.CENTER);
        bubble.add(south, BorderLayout.SOUTH);
        add(bubble, BorderLayout.WEST);

        bind(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "drydock.review.composer.cancel", this::close);
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK), "drydock.review.composer.add",
                () -> submit(pullRequestReview));
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.META_DOWN_MASK), "drydock.review.composer.add",
                () -> submit(pullRequestReview));
    }

    private void bind(KeyStroke key, String name, Runnable run) {
        text.getInputMap(JComponent.WHEN_FOCUSED).put(key, name);
        text.getActionMap().put(name, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) {
                run.run();
            }
        });
    }

    /** The composer's title (pure): "Comment on A.java, lines 10–12". */
    static String title(DiffSelection.Range range) {
        return "Comment on " + range.file() + ", " + lines(range.startKey(), range.endKey());
    }

    /** The note under the title when the selection was cut at its hunk; empty otherwise. */
    static Optional<String> note(DiffSelection.Range range) {
        return range.clamped()
                ? Optional.of("The selection is cut at the end of its hunk: a review comment cannot span hunks.")
                : Optional.empty();
    }

    private static String lines(String startKey, String endKey) {
        return startKey.equals(endKey)
                ? "line " + line(startKey)
                : "lines " + line(startKey) + "–" + line(endKey);
    }

    /** A key as the line a reader sees: {@code n10} is 10, {@code o10} is "old 10". */
    private static String line(String key) {
        return key.startsWith("o") ? "old " + key.substring(1) : key.substring(1);
    }

    /** The severity chip selected; Question when none is. */
    Severity chosenSeverity() {
        return severities.entrySet().stream().filter(entry -> entry.getValue().isSelected())
                .map(Map.Entry::getKey).findFirst().orElse(Severity.QUESTION);
    }

    /**
     * Scrolls the composer into view and puts the caret in its text, once
     * it has a place on screen: the inlay sits under every finding card of
     * its line, which can be below the visible part of the diff, and the
     * inlay host gives it its bounds only after it was inserted. EDT.
     */
    void focusText() {
        if (getHeight() > 0) {
            reveal();
            return;
        }
        addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) {
                if (getHeight() > 0) {
                    removeComponentListener(this);
                    EventQueue.invokeLater(ReviewCommentComposer.this::reveal);
                }
            }
        });
    }

    private void reveal() {
        if (closed) {
            return;
        }
        scrollRectToVisible(new Rectangle(0, 0, getWidth(), getHeight()));
        text.requestFocusInWindow();
    }

    /** The default button's label: Post to PR in a pull request review, Add Comment otherwise. */
    private String addLabel() {
        return pullRequestReview ? POST : ADD;
    }

    private void submit(boolean toPr) {
        String written = text.getText().strip();
        if (saving || closed || written.isEmpty()) {
            return;
        }
        setSaving(true, toPr || !pullRequestReview ? add : fix);
        notice.setVisible(false);
        CompletableFuture<Optional<String>> stored;
        try {
            stored = actions.submit(written, chosenSeverity(), toPr);
        } catch (RuntimeException e) {
            // Scheduling itself was refused (the executor is gone): no future will ever report it.
            setSaving(false, null);
            say("The comment was not saved: " + ReviewTabProvider.rootMessage(e));
            return;
        }
        stored.whenComplete((refusal, error) -> EventQueue.invokeLater(() -> {
            if (closed) {
                return;
            }
            setSaving(false, null);
            if (error != null) {
                say("The comment was not saved: " + ReviewTabProvider.rootMessage(error));
            } else if (refusal != null && refusal.isPresent()) {
                say(refusal.get());
            } else {
                close();
            }
        }));
    }

    private void setSaving(boolean now, JButton clicked) {
        saving = now;
        // "Saving…" goes on the button that was clicked; both stay off while it saves.
        add.setText(now && clicked == add ? SAVING : addLabel());
        fix.setText(now && clicked == fix ? SAVING : FIX);
        add.setEnabled(!now);
        fix.setEnabled(!now);
        text.setEnabled(!now);
        severities.values().forEach(chip -> chip.setEnabled(!now));
    }

    private void say(String message) {
        notice.setText(message);
        notice.setToolTipText(message); // the line clips in a narrow bubble; the tooltip keeps the words
        notice.setVisible(true);
    }

    private void close() {
        if (closed) {
            return;
        }
        closed = true;
        actions.close();
    }
}
