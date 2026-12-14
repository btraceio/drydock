package app.drydock.intellij.review;

import app.drydock.review.AnnotationStatus;
import app.drydock.review.Confidence;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.Severity;
import app.drydock.review.Triage;

import org.junit.jupiter.api.Test;

import java.awt.Dimension;
import java.awt.EventQueue;
import java.lang.reflect.InvocationTargetException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The inlay container's geometry over a width supplier (no editor): the
 * card is forced to the live text width — re-applied on every editor resize
 * — and the inlay reserves the card's whole height, so the diff's own
 * scrolling reaches all of a long finding.
 */
class FindingInlayContainerTest {

    private static final Instant NOW = Instant.parse("2026-10-25T12:00:00Z");

    @Test
    void theContainerForcesTheCardToTheLiveTextWidthAndReservesItsWholeHeight() throws Exception {
        AtomicInteger width = new AtomicInteger(500);
        AtomicReference<FindingInlayCard> card = new AtomicReference<>();

        onEdt(() -> card.set(new FindingInlayCard(finding(), Optional.empty(),
                Clock.fixed(NOW, java.time.ZoneOffset.UTC), noopCallbacks())));

        onEdt(() -> {
            FindingInlayContainer container = new FindingInlayContainer(card.get(), width::get);

            Dimension preferred = container.getPreferredSize();
            assertEquals(500, preferred.width, "the inlay is the editor text width, live");
            assertEquals(card.get().getPreferredSize().height, preferred.height,
                    "the whole card: nothing is cut off behind a scroll pane of the inlay's own");

            layOut(container); // as the editor does: only a laid-out tree passes an invalidation up
            width.set(250);
            container.editorResized();
            assertEquals(250, container.getPreferredSize().width, "a resize asks for the new width");
            // The inlay host answers with the width it really gives; the card wraps at that one.
            container.setSize(250, container.getHeight());
            assertTrue(container.getPreferredSize().height > preferred.height,
                    "narrower, the text wraps to more lines and the inlay grows with it");
        });
        // The card was told the width minus the container's margin, so its
        // text blocks wrap at the width they will actually be laid out at —
        // a long title never reports the unwrapped single-line width.
        onEdt(() -> assertTrue(card.get().getPreferredSize().width <= 250,
                "the card wraps at the assigned width, never the unwrapped width"));
    }

    @Test
    void aCardThatChangesHeightTellsTheOwnerOnce() throws Exception {
        AtomicInteger width = new AtomicInteger(500);
        AtomicInteger told = new AtomicInteger();
        AtomicReference<FindingInlayCard> card = new AtomicReference<>();
        onEdt(() -> {
            card.set(new FindingInlayCard(finding(), Optional.empty(),
                    Clock.fixed(NOW, java.time.ZoneOffset.UTC), noopCallbacks()));
            FindingInlayContainer container = new FindingInlayContainer(card.get(), width::get);
            layOut(container);
            container.onSizeChange(told::incrementAndGet);
            // A reply arrives: the card re-renders taller, invalidating more than once.
            card.get().update(finding().withReply(new ReviewAnnotation.Message("You", NOW, "Why here?")));
        });
        onEdt(() -> { }); // the coalesced check ran behind the update
        assertEquals(1, told.get(), "one report for the burst of invalidations");
    }

    /**
     * The inlay host may give less than the text width asked for (263 does):
     * the height must be the card's at the width given, or the lines that
     * wrap only at the narrower width are cut off.
     */
    @Test
    void theHeightIsMeasuredAtTheWidthTheHostReallyGives() throws Exception {
        AtomicInteger told = new AtomicInteger();
        onEdt(() -> {
            FindingInlayCard card = new FindingInlayCard(finding(), Optional.empty(),
                    Clock.fixed(NOW, java.time.ZoneOffset.UTC), noopCallbacks());
            FindingInlayContainer container = new FindingInlayContainer(card, () -> 1000);
            layOut(container);
            Dimension asked = container.getPreferredSize();
            container.onSizeChange(told::incrementAndGet);

            container.setSize(300, asked.height); // the host gives 300 of the 1000 asked for
            container.validate();

            Dimension given = container.getPreferredSize();
            assertEquals(1000, given.width, "it still asks for the text width");
            assertTrue(given.height > asked.height,
                    "at the width given the title wraps to more lines: " + asked.height + " -> " + given.height);
        });
        onEdt(() -> { });
        assertEquals(1, told.get(), "and the inlay is told to re-read the height");
    }

    // ---- fixtures -------------------------------------------------------------

    private static ReviewAnnotation finding() {
        return new ReviewAnnotation(
                "rs_a", "f1", "src/A.java", "n3", "n3",
                Severity.BLOCKING, Confidence.HIGH,
                Optional.of("This title is long enough that wrapping it at a few hundred pixels "
                        + "must take more than one line, otherwise the card truncates"), "reviewer",
                NOW.minus(Duration.ofHours(2)), List.of(), Optional.empty(), Optional.empty(),
                List.of(), List.of(new ReviewAnnotation.Message("reviewer", NOW, "This leaks.")),
                Optional.empty(), AnnotationStatus.OPEN,
                Optional.empty(), false, Triage.PROPOSED, Optional.empty());
    }

    /** Gives the container its preferred size and validates it, as the editor's inlay host does. */
    private static void layOut(FindingInlayContainer container) {
        container.addNotify(); // validate() is a no-op on a component that was never realised
        container.setSize(container.getPreferredSize());
        container.validate();
    }

    private static FindingInlayCard.Callbacks noopCallbacks() {
        return new FindingInlayCard.Callbacks() {
            @Override public void confirmPost() { }
            @Override public void confirmFix() { }
            @Override public void post() { }
            @Override public void dismiss() { }
            @Override public void delete() { }
            @Override public void undo() { }
            @Override public void comment(String text) { }
            @Override public void challenge(String text) { }
        };
    }

    /** Runs on the EDT: the card and the container are Swing components. */
    private static void onEdt(Runnable op) throws Exception {
        if (EventQueue.isDispatchThread()) {
            op.run();
            return;
        }
        try {
            EventQueue.invokeAndWait(op);
        } catch (InvocationTargetException e) {
            throw new AssertionError("the EDT runnable failed", e.getCause());
        }
    }
}
