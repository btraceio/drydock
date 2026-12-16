package app.drydock.intellij.review;

import app.drydock.review.DiffSelection;
import app.drydock.review.Severity;
import com.intellij.util.ui.JBUI;
import org.junit.jupiter.api.Test;

import javax.swing.JComponent;
import java.awt.Cursor;
import java.awt.EventQueue;
import java.awt.event.ActionEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.awt.event.MouseMotionListener;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The composer's lane choice: which button exists, and which lane each one submits. */
class ReviewCommentComposerTest {

    private static final DiffSelection.Range RANGE = new DiffSelection.Range("src/A.java", "n2", "n3", false);

    /** Records each submission's lane and leaves it pending, so the saving state can be read. */
    private static final class Recording implements ReviewCommentComposer.Actions {
        final List<Boolean> lanes = new ArrayList<>();
        final List<String> updates = new ArrayList<>();
        final CompletableFuture<Optional<String>> stored = new CompletableFuture<>();

        @Override
        public CompletableFuture<Optional<String>> submit(String text, Severity severity, boolean toPr) {
            lanes.add(toPr);
            return stored;
        }

        @Override
        public CompletableFuture<Optional<String>> update(String text, Severity severity) {
            updates.add(text + "/" + severity);
            return stored;
        }

        @Override
        public void close() {
        }
    }

    @Test
    void aPullRequestReviewOffersBothLanesAndEachButtonSendsItsOwn() {
        Recording actions = new Recording();
        ReviewCommentComposer[] composer = new ReviewCommentComposer[1];
        onEdt(() -> {
            composer[0] = new ReviewCommentComposer(RANGE, true, actions);
            assertEquals(ReviewCommentComposer.POST, composer[0].add.getText());
            assertTrue(composer[0].fix.isVisible());
            composer[0].text.setText("Rename it");
            composer[0].fix.doClick();
            assertEquals(List.of(false), actions.lanes, "Fix in Session goes to the session");
            assertEquals(ReviewCommentComposer.SAVING, composer[0].fix.getText(), "on the clicked button");
            assertEquals(ReviewCommentComposer.POST, composer[0].add.getText());
            assertFalse(composer[0].add.isEnabled());
        });

        actions.stored.complete(Optional.of("refused, so the composer stays open"));
        onEdt(() -> { }); // the completion's invokeLater runs before this one
        onEdt(() -> {
            assertEquals(ReviewCommentComposer.FIX, composer[0].fix.getText());
            composer[0].text.getActionMap().get("drydock.review.composer.add")
                    .actionPerformed(new ActionEvent(composer[0].text, ActionEvent.ACTION_PERFORMED, ""));
            assertEquals(List.of(false, true), actions.lanes, "Ctrl/Cmd+Enter posts, like the default button");
        });
    }

    @Test
    void aLocalReviewHasOneButtonForTheSession() {
        Recording actions = new Recording();
        onEdt(() -> {
            ReviewCommentComposer composer = new ReviewCommentComposer(RANGE, false, actions);
            assertEquals(ReviewCommentComposer.ADD, composer.add.getText());
            assertFalse(composer.fix.isVisible());
            composer.text.setText("Rename it");
            composer.add.doClick();
            assertEquals(List.of(false), actions.lanes);
        });
    }

    @Test
    void anEditingComposerStartsFromTheStoredCommentAndSavesWithoutALane() {
        Recording actions = new Recording();
        onEdt(() -> {
            ReviewCommentComposer composer = new ReviewCommentComposer(RANGE, true,
                    new ReviewCommentComposer.Prefill("rename it", Severity.BLOCKING), actions);
            assertEquals("rename it", composer.text.getText());
            assertTrue(composer.severities.get(Severity.BLOCKING).isSelected(), "the stored severity chip");
            assertFalse(composer.severities.get(Severity.QUESTION).isSelected());
            assertEquals(ReviewCommentComposer.SAVE, composer.add.getText(), "saving the edit, not adding");
            assertFalse(composer.fix.isVisible(), "the edit keeps the comment's lane");
            composer.text.setText("renamed it");
            composer.add.doClick();
            assertEquals(List.of(), actions.lanes, "no lane is named");
            assertEquals(List.of("renamed it/" + Severity.BLOCKING), actions.updates);
        });
    }

    @Test
    void anEditingComposerSaysWhySaveWithEmptyTextDidNothing() {
        Recording actions = new Recording();
        onEdt(() -> {
            ReviewCommentComposer composer = new ReviewCommentComposer(RANGE, false,
                    new ReviewCommentComposer.Prefill("rename it", Severity.QUESTION), actions);
            composer.text.setText("   ");
            composer.add.doClick();
            assertEquals(List.of(), actions.updates, "an empty edit is never sent");
            assertTrue(composer.notice.isVisible(), "the refusal is said, not swallowed");
            assertEquals(ReviewCommentComposer.EMPTY_EDIT, composer.notice.getText());
            assertTrue(composer.add.isEnabled(), "the reviewer can type and save again");
        });
    }

    @Test
    void aNewComposerWithEmptyTextStaysQuiet() {
        Recording actions = new Recording();
        onEdt(() -> {
            ReviewCommentComposer composer = new ReviewCommentComposer(RANGE, false, actions);
            composer.add.doClick();
            assertEquals(List.of(), actions.lanes);
            assertFalse(composer.notice.isVisible());
        });
    }

    @Test
    void draggingTheHeightGripDownGrowsTheTextArea() {
        Recording actions = new Recording();
        onEdt(() -> {
            ReviewCommentComposer composer = new ReviewCommentComposer(RANGE, false, actions);
            assertEquals(Cursor.S_RESIZE_CURSOR, composer.heightGrip.getCursor().getType(),
                    "the grip is the box's bottom edge");
            int start = JBUI.scale(100);
            composer.scroll.setSize(JBUI.scale(300), start);
            int pressY = 500;
            int down = JBUI.scale(50);
            drag(composer.heightGrip, MouseEvent.MOUSE_PRESSED, pressY);
            drag(composer.heightGrip, MouseEvent.MOUSE_DRAGGED, pressY + down);
            assertEquals(start + down, composer.scroll.getPreferredSize().height,
                    "the bottom edge follows the pointer down");

            composer.scroll.setSize(JBUI.scale(300), start + down);
            drag(composer.heightGrip, MouseEvent.MOUSE_PRESSED, pressY);
            drag(composer.heightGrip, MouseEvent.MOUSE_DRAGGED, pressY - down);
            assertEquals(start, composer.scroll.getPreferredSize().height, "and up again");
        });
    }

    /** Hands {@code grip}'s mouse listeners one event at screen y {@code yOnScreen}. EDT. */
    private static void drag(JComponent grip, int id, int yOnScreen) {
        MouseEvent event = new MouseEvent(grip, id, System.currentTimeMillis(), 0, 2, 2, 2, yOnScreen, 1,
                false, MouseEvent.BUTTON1);
        if (id == MouseEvent.MOUSE_PRESSED) {
            for (MouseListener listener : grip.getMouseListeners()) {
                listener.mousePressed(event);
            }
        } else {
            for (MouseMotionListener listener : grip.getMouseMotionListeners()) {
                listener.mouseDragged(event);
            }
        }
    }

    private static void onEdt(Runnable op) {
        if (EventQueue.isDispatchThread()) {
            op.run();
            return;
        }
        try {
            EventQueue.invokeAndWait(op);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted waiting for the EDT", e);
        } catch (InvocationTargetException e) {
            throw new AssertionError("the EDT runnable failed", e.getCause());
        }
    }
}
