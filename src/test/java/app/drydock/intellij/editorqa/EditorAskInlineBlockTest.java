package app.drydock.intellij.editorqa;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;

import app.drydock.domain.ManagedSessionId;
import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskLimits;
import app.drydock.editorqa.EditorAskPorts.Result;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.editorqa.EditorAskRecord.Status;
import com.intellij.openapi.actionSystem.KeyboardShortcut;
import com.intellij.openapi.actionSystem.impl.ActionButton;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.ui.JBMenuItem;
import com.intellij.openapi.ui.JBPopupMenu;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.components.JBTextArea;
import com.intellij.util.ui.UIUtil;

public class EditorAskInlineBlockTest extends BasePlatformTestCase {
    private static final String ROOT = "/checkout";
    private static final ManagedSessionId OWNER = ManagedSessionId.newId();

    public void testDiscardedPreviewFragmentsDoNotScheduleUiDeliveries() throws Exception {
        var notifications = new LinkedBlockingQueue<Boolean>();
        try (var model = new EditorAskUiModel(Runnable::run, 0)) {
            model.addListener(() -> notifications.add(true));
            model.answerDelta(ROOT, "turn", "a".repeat(EditorAskLimits.MAX_ANSWER_CHARS));
            assertNotNull(notifications.poll(5, TimeUnit.SECONDS));
            model.answerDelta(ROOT, "turn", "discarded");
            assertNull("discarding an over-limit fragment does not change the UI", notifications.poll(300, TimeUnit.MILLISECONDS));
        }
    }

    public void testDraftSendsOnlyOnAskAndBothAnswersStayInTheSameBlock() throws Exception {
        try (EditorAskUiModel model = new EditorAskUiModel(SwingUtilities::invokeLater, 0)) {
            List<String> questions = new ArrayList<>();
            List<String> admitted = new ArrayList<>();
            var block = new EditorAskInlineBlock("Ask Agent · A.java:2", ROOT, model, q -> {
                questions.add(q);
                var record = record(q, questions.size());
                model.recorded(ROOT, record);
                return CompletableFuture.completedFuture(new Result(true, record.id(), questions.size(), OWNER, null));
            }, admitted::add, () -> { });
            try {
                var surface = UIUtil.uiTraverser(block).filter(EditorAskThreadPanel.class).first();
                assertNotNull("the shared inlay shell is present", surface);
                var input = area(block, "Question for the agent");
                var ask = ask(block);
                assertTrue("the send shortcut is visible on the button",
                        ask.getText().contains(EditorAskInlineBlock.shortcutLabel()));
                input.setText("Why this API?");
                assertTrue(questions.isEmpty());
                ask.doClick();
                dispatch();
                assertEquals(List.of("Why this API?"), questions);
                assertFalse("one turn from this block at a time", ask.isEnabled());
                var first = model.row(ROOT, admitted.getFirst()).orElseThrow().record();
                model.recorded(ROOT, first.answered("It preserves the order.", Instant.EPOCH.plusSeconds(1)));
                await(ask::isEnabled);
                assertEquals("", input.getText());
                input.setText("What if it fails?\nOn the second run?");
                var map = input.getInputMap(JComponent.WHEN_FOCUSED);
                Object submitKey = map.get(EditorAskInlineBlock.submitShortcut());
                assertNotNull(submitKey);
                assertFalse("plain Enter still inserts a newline",
                        submitKey.equals(map.get(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0))));
                input.getActionMap().get(submitKey).actionPerformed(new ActionEvent(input, 0, "shortcut"));
                dispatch();
                var second = model.row(ROOT, admitted.getLast()).orElseThrow().record();
                model.recorded(ROOT, second.answered("The request is retried.", Instant.EPOCH.plusSeconds(2)));
                await(ask::isEnabled);
                assertEquals(List.of("Why this API?", "What if it fails?\nOn the second run?"),
                        messages(block, "You message"));
                assertEquals(List.of("It preserves the order.", "The request is retried."),
                        messages(block, "Agent message"));
            } finally {
                block.dispose();
            }
        }
    }

    public void testBothAdmissionAndDeliveryFailuresKeepTheDraftAndRetryButton() throws Exception {
        try (EditorAskUiModel model = new EditorAskUiModel(SwingUtilities::invokeLater, 0)) {
            var first = new CompletableFuture<Result>();
            var record = record("Why?", 1);
            List<String> questions = new ArrayList<>();
            var block = new EditorAskInlineBlock("Ask Agent · A.java:2", ROOT, model, q -> {
                questions.add(q);
                if (questions.size() == 1) {
                    return first;
                }
                model.recorded(ROOT, record);
                return CompletableFuture.completedFuture(new Result(true, record.id(), 1, OWNER, null));
            }, id -> { }, () -> { });
            try {
                var input = area(block, "Question for the agent");
                input.setText("Why?");
                ask(block).doClick();
                assertFalse(ask(block).isEnabled());
                first.completeExceptionally(new IllegalStateException("Backend unavailable"));
                dispatch();
                assertTrue(ask(block).isEnabled());
                assertEquals("Why?", input.getText());
                assertTrue(label(block, "Backend unavailable"));
                ask(block).doClick();
                dispatch();
                model.recorded(ROOT, record.settled(Status.FAILED_NOT_SENT, "Agent did not start"));
                await(() -> ask(block).isEnabled());
                assertEquals("Why?", input.getText());
                assertTrue(label(block, "Agent did not start"));
            } finally {
                block.dispose();
            }
        }
    }

    public void testAnInFlightTurnSettledByItsEndedSessionReleasesTheComposer() throws Exception {
        try (EditorAskUiModel model = new EditorAskUiModel(SwingUtilities::invokeLater, 0)) {
            var record = record("Why?", 1);
            var block = new EditorAskInlineBlock("Ask Agent · A.java:2", ROOT, model, q -> {
                model.recorded(ROOT, record);
                return CompletableFuture.completedFuture(new Result(true, record.id(), 1, OWNER, null));
            }, id -> { }, () -> { });
            try {
                area(block, "Question for the agent").setText("Why?");
                ask(block).doClick();
                dispatch();
                assertFalse("the composer is busy while its turn is in flight", ask(block).isEnabled());
                // Stopping the Q&A session ends its execution, and the lane settles the turn it held.
                String reason = "The agent session ended. The prompt may have been sent.";
                model.recorded(ROOT, record.settled(Status.INTERRUPTED_POSSIBLY_SENT, reason));
                await(() -> ask(block).isEnabled());
                assertTrue("the composer shows why the turn ended", label(block, reason));
            } finally {
                block.dispose();
            }
        }
    }

    public void testEscapeCollapsesFromInsideTheThreadWithoutAGlobalBinding() {
        var collapsed = new AtomicInteger();
        var shell = new EditorAskThreadPanel("Ask Agent", collapsed::incrementAndGet);
        var icon = UIUtil.uiTraverser(shell).filter(ActionButton.class).first();
        assertNotNull(icon);
        assertEquals("collapse is beside the gutter edge", BorderLayout.LINE_START,
                ((BorderLayout) icon.getParent().getLayout()).getConstraints(icon));
        assertTrue(Arrays.asList(icon.getAction().getShortcutSet().getShortcuts())
                .contains(new KeyboardShortcut(EditorAskThreadPanel.COLLAPSE_SHORTCUT, null)));
        assertTrue(label(shell, "Esc"));
        var binding = shell.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
                .get(EditorAskThreadPanel.COLLAPSE_SHORTCUT);
        assertNotNull(binding);
        assertNull(shell.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).get(EditorAskThreadPanel.COLLAPSE_SHORTCUT));
        shell.getActionMap().get(binding).actionPerformed(new ActionEvent(shell, 0, "escape"));
        assertEquals(1, collapsed.get());
        shell.dispose();
    }

    public void testHeadingShowsTheSelectedLinesAndExcludesTheExclusiveEndLine() {
        var selection = new EditorAskRecord.TextRange(5, 18, 0, 5, 3, 0);
        assertEquals("Ask Agent · A.java:1–3 · base side",
                EditorAskThreadPanel.heading("A.java", selection, EditorAskDiffOrigin.BASE));
        assertEquals("Ask Agent · A.java:1–3", EditorAskThreadPanel.heading("A.java", selection, null));
    }

    public void testTheHeadingTooltipShowsAMarkupFileNameLiterally() {
        String heading = EditorAskThreadPanel.heading("<html><b>x</b>.java", 0, 0, null);
        String tooltip = EditorAskThreadPanel.tooltip(heading);
        assertFalse("no markup from the file name survives", tooltip.contains("<b>"));
        assertTrue(tooltip.contains("&lt;html&gt;&lt;b&gt;x&lt;/b&gt;.java"));
        var shell = new EditorAskThreadPanel(heading, () -> { });
        var title = UIUtil.uiTraverser(shell).filter(JLabel.class).filter(l -> heading.equals(l.getText())).first();
        assertNotNull(title);
        assertEquals(tooltip, title.getToolTipText());
        shell.dispose();
    }

    public void testMessageBodiesOfferCopyPopupAndPerMessageCopyButton() throws Exception {
        try (EditorAskUiModel model = new EditorAskUiModel(SwingUtilities::invokeLater, 0)) {
            var block = new EditorAskInlineBlock("Ask Agent \u00b7 A.java:2", ROOT, model,
                    q -> {
                        throw new AssertionError("the copy test must not submit");
                    }, id -> { }, () -> { });
            try {
                block.seed(record("Why?", 1).answered("Because it is safe.", Instant.EPOCH));
                var body = area(block, "Agent message");
                var popup = (JBPopupMenu) body.getComponentPopupMenu();
                assertNotNull("the message text offers a right-click menu", popup);
                var copyItem = menuItem(popup, EditorAskThreadView.COPY);
                assertNotNull("the menu copies", copyItem);
                var selectAllItem = menuItem(popup, EditorAskThreadView.SELECT_ALL);
                assertNotNull("the menu selects all", selectAllItem);

                // no selection: Copy takes the whole message
                body.setCaretPosition(0);
                copyItem.doClick();
                assertEquals("Because it is safe.", clipboard());

                // a selection: Copy takes exactly the selection
                body.select(8, 10);
                copyItem.doClick();
                assertEquals("it", clipboard());

                // Select All replaces a partial selection with the whole message
                selectAllItem.doClick();
                assertEquals("Because it is safe.", body.getSelectedText());

                // the per-message button copies the whole message in one click
                var card = body.getParent();
                var heading = (JPanel) ((BorderLayout) card.getLayout()).getLayoutComponent(BorderLayout.NORTH);
                var button = UIUtil.uiTraverser(heading).filter(ActionButton.class).toList().getFirst();
                // Under the IDE's help-tooltip mode ActionButton routes tooltips through HelpTooltip,
                // so the component's tooltip property reads null; the action's description is the source.
                assertEquals(EditorAskThreadView.COPY_MESSAGE_TOOLTIP,
                        button.getAction().getTemplatePresentation().getDescription());
                assertEquals(EditorAskThreadView.COPY_MESSAGE_ACCESSIBLE,
                        button.getAccessibleContext().getAccessibleName());
                var feedback = UIUtil.uiTraverser(heading).filter(JLabel.class).toList().stream()
                        .filter(l -> EditorAskThreadView.COPIED_ACKNOWLEDGMENT.equals(
                                l.getAccessibleContext().getAccessibleName()))
                        .findFirst().orElseThrow();
                assertEquals("the acknowledgment starts blank", "", feedback.getText());
                var reserved = feedback.getPreferredSize();
                assertTrue("the blank acknowledgment still reserves its slot", reserved.width > 0);
                heading.setSize(300, heading.getPreferredSize().height);
                layoutTree(heading);
                var slotBounds = button.getParent().getBounds();
                var buttonAt = SwingUtilities.convertPoint(button.getParent(), button.getLocation(), heading);
                body.setCaretPosition(0);
                button.click();
                assertEquals("Because it is safe.", clipboard());

                // the click acknowledges itself in the reserved slot, without moving the heading
                assertEquals("the click shows the Copied acknowledgment", EditorAskThreadView.COPIED, feedback.getText());
                assertTrue("the acknowledgment stays laid out", feedback.isVisible());
                assertEquals("the shown acknowledgment fits the reserved slot", reserved, feedback.getPreferredSize());
                layoutTree(heading);
                assertEquals("showing the acknowledgment does not resize the heading's copy slot", slotBounds,
                        button.getParent().getBounds());
                assertEquals("showing the acknowledgment does not move the copy button", buttonAt,
                        SwingUtilities.convertPoint(button.getParent(), button.getLocation(), heading));
                await(() -> feedback.getText().isEmpty());
                assertEquals("the acknowledgment clears itself", "", feedback.getText());
                assertEquals("the cleared acknowledgment keeps its slot", reserved, feedback.getPreferredSize());
            } finally {
                block.dispose();
            }
        }
    }

    private static void layoutTree(Container container) {
        container.doLayout();
        for (Component child : container.getComponents()) {
            if (child instanceof Container nested) {
                layoutTree(nested);
            }
        }
    }

    private static JBMenuItem menuItem(JBPopupMenu popup, String text) {
        for (Component item : popup.getComponents()) {
            if (item instanceof JBMenuItem mi && text.equals(mi.getText())) {
                return mi;
            }
        }
        return null;
    }

    private static String clipboard() throws Exception {
        return CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor);
    }

    public void testShortThreadFitsInsteadOfJumpingToTheEnd() {
        var shell = new EditorAskThreadPanel("Ask Agent", () -> { });
        shell.replace(List.of(record("Why?", 1).answered("Because it is safe.", Instant.EPOCH)));
        var pane = UIUtil.uiTraverser(shell).filter(JViewport.class).first();
        assertNotNull(pane);
        assertEquals(0, pane.getViewPosition().y);
        assertTrue("a short exchange doesn't reserve a full transcript viewport", shell.getPreferredSize().height < 200);
        shell.dispose();
    }

    public void testThreadDistinguishesSpeakersAndWrapsLongRepliesAtTheViewportWidth() {
        var view = new EditorAskThreadView();
        var viewport = new JViewport();
        viewport.setView(view);
        viewport.setSize(470, 180);
        String reply = "This answer contains several words and should wrap naturally. ".repeat(12);
        view.append("Why?", reply, true);
        view.viewportChanged();
        List<JBTextArea> messages = UIUtil.uiTraverser(view).filter(JBTextArea.class).toList();
        assertEquals(2, messages.size());
        var question = messages.getFirst();
        var answer = messages.getLast();
        assertFalse(question.getParent().getBackground().equals(answer.getParent().getBackground()));
        assertEquals(reply, answer.getText());
        int wideHeight = view.getPreferredSize().height;
        viewport.setSize(210, 180);
        view.viewportChanged();
        assertTrue("long thread grows vertically, not horizontally", view.getPreferredSize().height > wideHeight);
        assertTrue(view.getScrollableTracksViewportWidth());
    }

    private static EditorAskRecord record(String question, long sequence) {
        return new EditorAskRecord(EditorAskRecord.newId(), sequence, OWNER, "A.java",
                new EditorAskRecord.TextRange(4, 7, 1, 0, 1, 3), "bar", question, Instant.EPOCH,
                Status.AWAITING, null, null, null, null);
    }

    private static JButton ask(EditorAskInlineBlock block) {
        return UIUtil.uiTraverser(block).filter(JButton.class).toList().stream()
                .filter(b -> "Ask".equals(b.getAccessibleContext().getAccessibleName())).findFirst().orElseThrow();
    }

    private static JBTextArea area(EditorAskInlineBlock block, String name) {
        return UIUtil.uiTraverser(block).filter(JBTextArea.class).toList().stream()
                .filter(a -> name.equals(a.getAccessibleContext().getAccessibleName())).findFirst().orElseThrow();
    }

    private static List<String> messages(EditorAskInlineBlock block, String name) {
        return UIUtil.uiTraverser(block).filter(JBTextArea.class).toList().stream()
                .filter(a -> name.equals(a.getAccessibleContext().getAccessibleName()))
                .map(JBTextArea::getText).toList();
    }

    private static boolean label(JComponent block, String text) {
        return UIUtil.uiTraverser(block).filter(JLabel.class).toList().stream().anyMatch(l -> text.equals(l.getText()));
    }

    private static void await(BooleanSupplier settled) throws InterruptedException {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (!settled.getAsBoolean() && System.nanoTime() < deadline) {
            dispatch();
            Thread.sleep(5);
        }
        assertTrue("inline turn did not settle", settled.getAsBoolean());
    }

    private static void dispatch() {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
    }
}
