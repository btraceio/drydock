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
    private List<EditorAskRecord> records = List.of();
    private boolean disposed;

    EditorAskInlayCard(String heading, List<EditorAskRecord> records, ZoneId zone, Runnable openSession,
                       Runnable followUp, Runnable collapse) {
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
        thread.actions(ask, history);
        add(thread, BorderLayout.CENTER);
        update(records);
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
        ask.setEnabled(record.isSettled());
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
