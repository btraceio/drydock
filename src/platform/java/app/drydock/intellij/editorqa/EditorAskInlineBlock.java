package app.drydock.intellij.editorqa;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.List;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import javax.swing.AbstractAction;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;

import com.intellij.openapi.util.SystemInfo;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.util.ui.JBFont;
import com.intellij.util.ui.JBUI;

import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskLimits;
import app.drydock.editorqa.EditorAskPorts.Result;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.editorqa.EditorAskRecord.Status;
import app.drydock.intellij.review.ReviewDiffRequests;

import com.intellij.diff.FrameDiffTool;

/** One visible conversation about a frozen range. Closing its view does not cancel an admitted turn. */
final class EditorAskInlineBlock extends JPanel {
    private static final String CONVERTED = "Converted to a review comment: the conversation is closed";
    private static final String CONVERT = "Convert to comment";

    private final EditorAskComposerPanel.Sink sink;
    private final EditorAskUiModel model;
    private final String checkout;
    private final Consumer<String> accepted;
    private final Runnable removeListener;
    private final EditorAskThreadPanel thread;
    private final NavigableMap<Long, EditorAskRecord> exchanges = new TreeMap<>();
    private final JBTextArea draft = new JBTextArea(2, 36);
    private final JButton ask = new JButton("Ask  " + shortcutLabel());
    /** Review-only: turns the answer into a review comment; null when this block is not in a review. */
    private final ReviewDiffRequests.AskSource.Conversion conversion;
    private final JLabel status = EditorAskThreadPanel.label(" ");
    private final JBTextArea preview = new JBTextArea();
    /** Review-only companion of {@link #ask}; null when this block is not in a review. */
    private final JButton convert;
    private final EditorAskDiffOrigin side;
    private final FrameDiffTool.DiffViewer viewer;
    private final BiConsumer<String, List<EditorAskRecord>> freeze;
    private String pendingId;
    private boolean busy;
    private boolean frozen;
    private boolean disposed;

    EditorAskInlineBlock(String heading, String checkout, EditorAskUiModel model, EditorAskComposerPanel.Sink sink,
                         Consumer<String> accepted, Runnable collapse) {
        this(heading, checkout, model, sink, accepted, collapse, null, null, null, null);
    }

    EditorAskInlineBlock(String heading, String checkout, EditorAskUiModel model, EditorAskComposerPanel.Sink sink,
                         Consumer<String> accepted, Runnable collapse, EditorAskDiffOrigin side,
                         FrameDiffTool.DiffViewer viewer, ReviewDiffRequests.AskSource.Conversion conversion,
                         BiConsumer<String, List<EditorAskRecord>> freeze) {
        super(new BorderLayout());
        this.checkout = Objects.requireNonNull(checkout);
        this.model = Objects.requireNonNull(model);
        this.sink = Objects.requireNonNull(sink);
        this.accepted = Objects.requireNonNull(accepted);
        this.side = side;
        this.viewer = viewer;
        this.conversion = conversion;
        this.freeze = freeze;
        setOpaque(false);
        thread = new EditorAskThreadPanel(heading, collapse);
        add(thread, BorderLayout.CENTER);

        draft.setFont(JBFont.regular());
        draft.setMargin(JBUI.insets(5, 7));
        draft.setLineWrap(true);
        draft.setWrapStyleWord(true);
        draft.getEmptyText().setText("Type a question about the selection…");
        draft.getAccessibleContext().setAccessibleName("Question for the agent");
        draft.getInputMap(JComponent.WHEN_FOCUSED).put(submitShortcut(), "drydock.ask.submit");
        draft.getActionMap().put("drydock.ask.submit", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent event) {
                submit();
            }
        });
        ask.getAccessibleContext().setAccessibleName("Ask");
        ask.setToolTipText("Send question (" + shortcutLabel() + ")");
        ask.addActionListener(e -> submit());
        JButton convert = null;
        if (conversion != null) {
            convert = new JButton(CONVERT);
            convert.getAccessibleContext().setAccessibleName(CONVERT);
            convert.setToolTipText("Turn the agent's answer into a review comment on these lines; the conversation closes");
            convert.addActionListener(e -> convert());
        }
        this.convert = convert;
        preview.setEditable(false);
        preview.setLineWrap(true);
        preview.setWrapStyleWord(true);
        preview.setFont(JBFont.regular());
        preview.setMargin(JBUI.insets(5, 7));
        preview.getAccessibleContext().setAccessibleName("Answer as it arrives");
        preview.setVisible(false);
        JPanel footer = new JPanel(new BorderLayout(JBUI.scale(8), 0));
        footer.setOpaque(false);
        footer.add(status, BorderLayout.CENTER);
        if (convert == null) {
            footer.add(ask, BorderLayout.LINE_END);
        } else {
            JPanel east = new JPanel(new FlowLayout(FlowLayout.RIGHT, JBUI.scale(5), 0));
            east.setOpaque(false);
            east.add(convert);
            east.add(ask);
            footer.add(east, BorderLayout.LINE_END);
        }
        JPanel composer = new JPanel(new BorderLayout(0, JBUI.scale(4)));
        composer.setOpaque(false);
        composer.add(preview, BorderLayout.NORTH);
        composer.add(new JBScrollPane(draft), BorderLayout.CENTER);
        composer.add(footer, BorderLayout.SOUTH);
        thread.footer(composer);
        removeListener = model.addListener(this::refresh);
    }

    static String shortcutLabel() {
        return SystemInfo.isMac ? "⌘↵" : "Ctrl+Enter";
    }

    static KeyStroke submitShortcut() {
        return KeyStroke.getKeyStroke(KeyEvent.VK_ENTER,
                SystemInfo.isMac ? InputEvent.META_DOWN_MASK : InputEvent.CTRL_DOWN_MASK);
    }

    /** Show the exchange again when the user continues from a restored source card. */
    void seed(EditorAskRecord record) {
        merge(List.of(record));
    }

    void merge(List<EditorAskRecord> records) {
        boolean changed = false;
        for (var record : records) {
            if (record.isSettled() && record.status() != Status.FAILED_NOT_SENT) {
                changed |= !record.equals(exchanges.put(record.acceptanceSequence(), record));
            }
        }
        if (changed) {
            trim();
            thread.replace(List.copyOf(exchanges.values()));
            draft.getEmptyText().setText("Type a follow-up…");
        }
        if (EditorAskThreads.frozen(List.copyOf(exchanges.values()))) {
            setFrozen();
        }
    }

    /** Closes the conversation: no further turn can be asked into it. EDT. */
    private void setFrozen() {
        if (frozen) {
            return;
        }
        frozen = true;
        ask.setEnabled(false);
        if (convert != null) {
            convert.setVisible(false);
        }
        draft.setEnabled(false);
        draft.setText("");
        status.setText(CONVERTED);
    }

    /**
     * Offers the thread's last answer as a review comment; on a stored one the
     * whole thread freezes. EDT.
     */
    private void convert() {
        if (frozen || busy || disposed || conversion == null) {
            return;
        }
        EditorAskRecord answered = null;
        for (var record : exchanges.values()) {
            if (record.status() == Status.ANSWERED) {
                answered = record;
            }
        }
        if (answered == null) {
            return;
        }
        setBusy(true);
        try {
            conversion.comment(answered, side, viewer, answered.answer()).whenComplete((result, error) ->
                    SwingUtilities.invokeLater(() -> converted(result, error)));
        } catch (RuntimeException e) {
            converted(null, e);
        }
    }

    private void converted(ReviewDiffRequests.AskSource.Conversion.Result result, Throwable error) {
        if (disposed) {
            return;
        }
        setBusy(false);
        if (error != null) {
            status.setText(EditorAskService.reason(error));
            return;
        }
        if (result != null && result.ok()) {
            freeze.accept(checkout, List.copyOf(exchanges.values()));
            setFrozen();
            return;
        }
        if (result != null && result.refusal() != null) {
            status.setText(result.refusal());
        }
    }

    void resizeWith(Runnable resize) {
        thread.resizeWith(resize);
    }

    void focusDraft() {
        EditorAskThreadPanel.focusWhenReady(draft, () -> !disposed && draft.isEnabled());
    }

    void dispose() {
        disposed = true;
        thread.dispose();
        removeListener.run();
    }

    private void submit() {
        if (busy || frozen || disposed) {
            return;
        }
        String question = draft.getText();
        try {
            EditorAskLimits.checkQuestion(question);
        } catch (EditorAskLimits.RejectedInputException e) {
            status.setText(e.getMessage());
            return;
        }
        setBusy(true);
        status.setText("Submitting…");
        try {
            sink.submit(question).whenComplete((result, error) ->
                    SwingUtilities.invokeLater(() -> admitted(result, error)));
        } catch (RuntimeException e) {
            admitted(null, e);
        }
    }

    private void admitted(Result result, Throwable error) {
        if (result != null && result.accepted()) {
            // Admission belongs to the lane. Keep a collapsed record collapsed even if this view just closed.
            accepted.accept(result.id());
        }
        if (disposed) {
            return;
        }
        if (error != null || result == null || !result.accepted()) {
            status.setText(error != null ? EditorAskService.reason(error)
                    : result == null ? "The question was not sent." : result.refusal());
            setBusy(false);
            focusDraft();
            return;
        }
        pendingId = result.id();
        status.setText("Queued");
        refresh();
    }

    private void refresh() {
        if (disposed || pendingId == null) {
            return;
        }
        model.row(checkout, pendingId).ifPresent(row -> {
            status.setText(row.label());
            showPreview(row.preview());
            var record = row.record();
            if (!record.isSettled()) {
                return;
            }
            pendingId = null;
            showPreview(null);
            if (record.status() != Status.FAILED_NOT_SENT) {
                append(record, row.label());
                draft.setText("");
            }
            setBusy(false);
        });
    }

    /** The streamed answer while the turn runs; gone the moment the settled record lands. */
    private void showPreview(String text) {
        if (text == null || text.isBlank()) {
            if (preview.isVisible()) {
                preview.setText("");
                preview.setVisible(false);
            }
            return;
        }
        preview.setText(text);
        preview.setCaretPosition(text.length());
        preview.setVisible(true);
    }

    private void append(EditorAskRecord record, String label) {
        if (exchanges.isEmpty() || record.acceptanceSequence() > exchanges.lastKey()) {
            exchanges.put(record.acceptanceSequence(), record);
            trim();
            thread.append(record, label, true);
            draft.getEmptyText().setText("Type a follow-up…");
        } else {
            merge(List.of(record));
        }
    }

    private void trim() {
        while (exchanges.size() > EditorAskThreadView.LIMIT) {
            exchanges.pollFirstEntry();
        }
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        ask.setEnabled(!busy);
        // Keep the focused field enabled but read-only while it owns a turn.
        draft.setEditable(!busy);
    }
}
