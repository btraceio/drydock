package app.drydock.intellij.editorqa;

import java.awt.BorderLayout;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;

import app.drydock.editorqa.EditorAskRecord;

/** A restored exchange uses the same shell and message layout as the live inline thread. */
final class EditorAskInlayCard extends JPanel {
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofLocalizedDateTime(FormatStyle.SHORT).withLocale(Locale.getDefault());

    private final EditorAskThreadPanel thread;
    private final ZoneId zone;
    private final JButton history = new JButton("History");
    private final JButton ask = new JButton("Ask");
    /** Review-only: turns the answer into a review comment; null when the card has no review behind it. */
    private final JButton convert;
    private final JLabel notice = EditorAskThreadPanel.label("");
    private List<EditorAskRecord> records = List.of();
    private boolean disposed;

    EditorAskInlayCard(String heading, List<EditorAskRecord> records, ZoneId zone, Runnable openSession,
                       Runnable followUp, Runnable collapse) {
        this(heading, records, zone, openSession, followUp, collapse, null);
    }

    EditorAskInlayCard(String heading, List<EditorAskRecord> records, ZoneId zone, Runnable openSession,
                       Runnable followUp, Runnable collapse, Runnable convertAll) {
        super(new BorderLayout());
        setOpaque(false);
        this.zone = Objects.requireNonNull(zone);
        thread = new EditorAskThreadPanel(heading, collapse);
        history.addActionListener(e -> {
            if (!disposed) {
                openSession.run();
            }
        });
        ask.addActionListener(e -> {
            if (!disposed) {
                followUp.run();
            }
        });
        if (convertAll == null) {
            convert = null;
        } else {
            convert = new JButton("Convert to comment");
            convert.getAccessibleContext().setAccessibleName("Convert to comment");
            convert.setToolTipText("Turn the agent's answer into a review comment on these lines; the conversation closes");
            convert.addActionListener(e -> {
                if (!disposed) {
                    convertAll.run();
                }
            });
        }
        notice.setVisible(false);
        if (convert == null) {
            thread.actions(ask, history, notice);
        } else {
            thread.actions(ask, convert, history, notice);
        }
        add(thread, BorderLayout.CENTER);
        update(records);
    }

    /** Shows a one-line refusal (a conversion that did not land) beside the actions. */
    void say(String message) {
        if (disposed) {
            return;
        }
        notice.setText(message);
        notice.setToolTipText(message); // the line clips in a narrow card; the tooltip keeps the words
        notice.setVisible(true);
        revalidate();
        repaint();
    }

    /**
     * Sits the card out while a conversion runs: no second composer may open
     * from a second click. A frozen card stays frozen — the buttons' states
     * are {@link #update}'s, not this method's.
     */
    void converting(boolean busy) {
        if (disposed) {
            return;
        }
        var record = records.isEmpty() ? null : records.getLast();
        boolean settled = record != null && record.isSettled() && !EditorAskThreads.frozen(records);
        ask.setEnabled(!busy && settled);
        if (convert != null) {
            convert.setEnabled(!busy && settled);
        }
    }

    void focusCollapse() {
        thread.focusCollapse();
    }

    void resizeWith(Runnable resize) {
        thread.resizeWith(resize);
    }

    /** Replaces the saved turns for this anchor; ignored once disposed, and for an empty list. */
    void update(List<EditorAskRecord> updated) {
        if (disposed || updated.isEmpty() || updated.equals(records)) {
            return;
        }
        records = List.copyOf(updated);
        var record = records.getLast();
        boolean frozen = EditorAskThreads.frozen(records);
        ask.setEnabled(!frozen && record.isSettled());
        if (convert != null) {
            convert.setEnabled(!frozen && record.isSettled());
        }
        if (frozen) {
            notice.setText("Converted to a review comment: the conversation is closed");
            notice.setVisible(true);
        }
        thread.replace(records);
        Instant at = record.answeredAt() != null ? record.answeredAt() : record.askedAt();
        history.setToolTipText("Open Q&A history · " + TIME.format(at.atZone(zone)));
    }

    /** Detaches the card: later updates and clicks are no-ops. Idempotent. */
    void dispose() {
        disposed = true;
        thread.dispose();
    }

    boolean isDisposed() {
        return disposed;
    }

    JComponent openSessionButton() {
        return history;
    }

    String questionText() {
        return records.isEmpty() ? "" : records.getLast().question();
    }

    String bodyText() {
        if (records.isEmpty()) {
            return "";
        }
        var record = records.getLast();
        return record.answer() != null ? record.answer()
                : record.isSettled() ? EditorAskUiModel.labelFor(record, record.failureReason())
                : "Waiting for the agent's answer…";
    }
}
