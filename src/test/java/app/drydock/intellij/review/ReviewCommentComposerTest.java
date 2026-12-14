package app.drydock.intellij.review;

import app.drydock.review.DiffSelection;
import app.drydock.review.Severity;
import org.junit.jupiter.api.Test;

import java.awt.EventQueue;
import java.awt.event.ActionEvent;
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
        final CompletableFuture<Optional<String>> stored = new CompletableFuture<>();

        @Override
        public CompletableFuture<Optional<String>> submit(String text, Severity severity, boolean toPr) {
            lanes.add(toPr);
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
