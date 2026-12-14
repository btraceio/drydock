package app.drydock.intellij.review;

import app.drydock.review.AnnotationStatus;
import app.drydock.review.Confidence;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.Severity;
import app.drydock.review.Triage;

import org.junit.jupiter.api.Test;

import java.awt.Component;
import java.awt.Container;
import java.awt.EventQueue;
import java.lang.reflect.InvocationTargetException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.intellij.ui.AnimatedIcon;
import com.intellij.util.ui.UIUtil;
import com.intellij.ui.components.JBLabel;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTextField;
import java.awt.Font;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * The inlay card as a pure Swing component (AC1's card half and AC8's
 * UI-side progress contract): which severity, title, author/age, drift hint,
 * thread messages and state-specific actions each finding state shows, that
 * clicks and Enter invoke the injected callbacks only — with the controls
 * disabled and progress showing before the callback runs — and that every
 * completion and disposal path clears the progress. The card never touches a
 * store, so everything here runs headless on the EDT with a fixed clock.
 */
class FindingInlayCardTest {

    private static final Instant NOW = Instant.parse("2026-10-25T12:00:00Z");
    private static final String AGO_2H = "2h ago";
    private static final String FIRST_MESSAGE = "reviewer · " + AGO_2H + ": This leaks.";

    // ---- fixtures -----------------------------------------------------------

    private static Clock clock() {
        return Clock.fixed(NOW, ZoneOffset.UTC);
    }

    private static ReviewAnnotation finding(Triage triage, AnnotationStatus status) {
        return new ReviewAnnotation(
                "s1", "f1", "src/A.java", "n3", "n3",
                Severity.BLOCKING, Confidence.HIGH, Optional.of("Leak"), "reviewer",
                NOW.minus(Duration.ofHours(2)), List.of(), Optional.empty(), Optional.empty(),
                List.of(), thread("reviewer", "This leaks."), Optional.empty(), status,
                Optional.empty(), false, triage, Optional.empty());
    }

    private static List<ReviewAnnotation.Message> thread(String... authorThenText) {
        List<ReviewAnnotation.Message> messages = new ArrayList<>();
        for (int i = 0; i < authorThenText.length; i += 2) {
            messages.add(new ReviewAnnotation.Message(authorThenText[i],
                    NOW.minus(Duration.ofHours(2)), authorThenText[i + 1]));
        }
        return messages;
    }

    private static FindingInlayCard card(ReviewAnnotation finding, Recording owner, Optional<String> drift) {
        FindingInlayCard[] out = new FindingInlayCard[1];
        onEdt(() -> out[0] = new FindingInlayCard(finding, drift, clock(), owner));
        owner.card = out[0];
        return out[0];
    }

    private static FindingInlayCard card(ReviewAnnotation finding, Recording owner) {
        return card(finding, owner, Optional.empty());
    }

    @Test void theCardRestylesItsPersistentProgressLabelItself() {
        ReviewAnnotation finding = finding(Triage.PROPOSED, AnnotationStatus.OPEN);
        Recording owner = new Recording();
        FindingInlayCard card = card(finding, owner);
        try {
            JBLabel progress = UIUtil.uiTraverser(card).filter(JBLabel.class).toList().stream()
                    .filter(label -> label.getIcon() instanceof AnimatedIcon).findFirst().orElseThrow();
            Font corrupt = new Font(Font.DIALOG, Font.ITALIC, 7);
            progress.setFont(corrupt);
            JPanel host = new JPanel();
            host.add(card);
            ReviewTypography.restyle(host);
            assertEquals(corrupt, progress.getFont(),
                    "the card is marked: the host's restyle walk does not enter it");
            card.updateUI();
            assertEquals(ReviewTypography.font(ReviewTypography.Role.META), progress.getFont(),
                    "the card's own render path re-applies the persistent label");
        } finally {
            onEdt(card::dispose);
        }
    }

    /** Records every callback plus what the card looked like at the moment the callback ran. */
    private static class Recording implements FindingInlayCard.Callbacks {
        final List<String> calls = new ArrayList<>();
        final List<Boolean> busyAtCall = new ArrayList<>();
        final List<Boolean> progressAtCall = new ArrayList<>();
        FindingInlayCard card;

        @Override public void confirmPost() { record("confirmPost"); }
        @Override public void confirmFix() { record("confirmFix"); }
        @Override public void post() { record("post"); }
        @Override public void dismiss() { record("dismiss"); }
        @Override public void delete() { record("delete"); }
        @Override public void undo() { record("undo"); }
        @Override public void comment(String text) { record("comment:" + text); }
        @Override public void challenge(String text) { record("challenge:" + text); }

        void record(String what) {
            calls.add(what);
            busyAtCall.add(card.isBusy());
            progressAtCall.add(card.progressVisible());
        }
    }

    /** A card of a pull request review: Confirm Post is offered beside Confirm Fix. */
    private static FindingInlayCard prCard(ReviewAnnotation finding, Recording owner) {
        FindingInlayCard card = card(finding, owner);
        onEdt(() -> card.setPullRequestReview(true));
        return card;
    }

    // ---- the actions a card offers --------------------------------------------

    @Test
    void theActionsFollowTheTriageAndWhetherThereIsAPullRequest() {
        ReviewAnnotation proposed = finding(Triage.PROPOSED, AnnotationStatus.OPEN);
        ReviewAnnotation decided = finding(Triage.CONFIRMED, AnnotationStatus.OPEN);
        assertEquals(List.of(FindingInlayCard.Action.CONFIRM_FIX, FindingInlayCard.Action.DISMISS,
                        FindingInlayCard.Action.CHALLENGE),
                FindingInlayCard.actionsFor(proposed, false), "a local review has only the session to fix it");
        assertEquals(List.of(FindingInlayCard.Action.CONFIRM_POST, FindingInlayCard.Action.CONFIRM_FIX,
                        FindingInlayCard.Action.DISMISS, FindingInlayCard.Action.CHALLENGE),
                FindingInlayCard.actionsFor(proposed, true), "a pull request review can post it or have it fixed");
        assertEquals(List.of(FindingInlayCard.Action.UNDO), FindingInlayCard.actionsFor(decided, false));
        assertEquals(List.of(FindingInlayCard.Action.UNDO), FindingInlayCard.actionsFor(decided, true));
    }

    private static ReviewAnnotation ownComment(Triage triage, boolean postToPr) {
        return ReviewAnnotation.human("s1", "src/A.java", "n3", "n3",
                new ReviewAnnotation.Message("You", NOW, "Rename it")).withPostToPr(postToPr).withTriage(triage);
    }

    @Test
    void theReviewersOwnCommentOffersTheOtherLaneAndDelete() {
        assertEquals(List.of(FindingInlayCard.Action.MOVE_TO_FIX, FindingInlayCard.Action.DELETE),
                FindingInlayCard.actionsFor(ownComment(Triage.CONFIRMED, true), true), "waiting to be posted");
        assertEquals(List.of(FindingInlayCard.Action.MOVE_TO_POST, FindingInlayCard.Action.DELETE),
                FindingInlayCard.actionsFor(ownComment(Triage.CONFIRMED, false), true), "waiting for the session");
        assertEquals(List.of(FindingInlayCard.Action.DELETE),
                FindingInlayCard.actionsFor(ownComment(Triage.CONFIRMED, false), false),
                "a local review has only the session lane");
        assertEquals(List.of(FindingInlayCard.Action.MOVE_TO_POST, FindingInlayCard.Action.MOVE_TO_FIX,
                        FindingInlayCard.Action.DELETE),
                FindingInlayCard.actionsFor(ownComment(Triage.PROPOSED, true), true), "left proposed by an Undo");
        assertEquals(List.of(), FindingInlayCard.actionsFor(ownComment(Triage.CONFIRMED, false)
                .withStatus(AnnotationStatus.SENT), true), "posted or handed to the session: it left");
        assertEquals(List.of(), FindingInlayCard.actionsFor(ownComment(Triage.CONFIRMED, false)
                .withStatus(AnnotationStatus.ADDRESSED), true), "the agent addressed it: it left");
        assertEquals(List.of(), FindingInlayCard.actionsFor(ownComment(Triage.CONFIRMED, true)
                .withGithub(new ReviewAnnotation.GitHubComment(7, "https://example.test/c/7", false)), true),
                "a posted comment lives on the pull request");
    }

    @Test
    void theReviewersOwnCommentHasNoReplyBoxAndItsLinksCallTheOwner() {
        Recording owner = new Recording();
        FindingInlayCard card = prCard(ownComment(Triage.CONFIRMED, true), owner);

        onEdt(() -> {
            assertEquals(List.of("Fix in Session", "Delete"), buttonTexts(card));
            assertFalse(commentField(card).isVisible());
            assertTrue(commentField(card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), new Recording()))
                    .isVisible(), "an agent's finding keeps its reply box");
            button(card, "Fix in Session").doClick();
        });
        onEdt(card::complete);
        onEdt(() -> button(card, "Delete").doClick());
        onEdt(card::complete);
        onEdt(() -> card.update(ownComment(Triage.CONFIRMED, false)));
        onEdt(() -> button(card, "Post to PR").doClick());
        assertEquals(List.of("confirmFix", "delete", "post"), owner.calls);
    }

    @Test
    void aPullRequestCardOffersBothWaysToConfirm() {
        Recording owner = new Recording();
        FindingInlayCard card = prCard(finding(Triage.PROPOSED, AnnotationStatus.OPEN), owner);

        onEdt(() -> {
            assertEquals(List.of("Confirm Post", "Confirm Fix", "Won't fix", "Challenge"), buttonTexts(card));
            button(card, "Confirm Post").doClick();
        });
        assertEquals(List.of("confirmPost"), owner.calls);
        assertTrue(owner.busyAtCall.get(0), "a store change: the card is busy until its owner completes it");
        onEdt(card::complete);
        onEdt(() -> button(card, "Confirm Fix").doClick());
        assertEquals(List.of("confirmPost", "confirmFix"), owner.calls);
    }

    @Test
    void challengeSendsTheCommentFieldAndAsksForAQuestionWhenItIsEmpty() {
        Recording owner = new Recording();
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), owner);

        onEdt(() -> button(card, "Challenge").doClick());
        assertTrue(owner.calls.isEmpty(), "no question, nothing sent");

        onEdt(() -> {
            commentField(card).setText("  Is it really leaking?  ");
            button(card, "Challenge").doClick();
        });
        assertEquals(List.of("challenge:Is it really leaking?"), owner.calls);
    }

    // ---- component state matrix ----------------------------------------------

    @Test
    void proposedShowsConfirmFixWontFixAndChallengeWithoutAPullRequest() {
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), new Recording());

        onEdt(() -> {
            assertEquals(List.of("Confirm Fix", "Won't fix", "Challenge"), buttonTexts(card));
            assertTrue(button(card, "Confirm Fix").isEnabled());
            assertFalse(card.stateVisible());
        });
    }

    /** A confirmed finding says which lane it waits in; without a pull request there is only the session's. */
    @Test
    void theStateTagNamesTheLaneAConfirmedFindingWaitsIn() {
        ReviewAnnotation toPost = finding(Triage.CONFIRMED, AnnotationStatus.OPEN).withPostToPr(true);
        ReviewAnnotation toFix = finding(Triage.CONFIRMED, AnnotationStatus.OPEN).withPostToPr(false);

        FindingInlayCard posting = prCard(toPost, new Recording());
        FindingInlayCard fixing = prCard(toFix, new Recording());
        FindingInlayCard local = card(toPost, new Recording());

        onEdt(() -> {
            assertEquals("To post", posting.stateText());
            assertEquals("To fix", fixing.stateText());
            assertEquals("To fix", local.stateText(), "no pull request to post to");
        });
    }

    @Test
    void confirmedAndDismissedKeepTheCardAndExposeUndo() {
        FindingInlayCard confirmed = card(finding(Triage.CONFIRMED, AnnotationStatus.OPEN), new Recording());
        FindingInlayCard dismissed = card(finding(Triage.DISMISSED, AnnotationStatus.OPEN), new Recording());

        onEdt(() -> {
            assertEquals(List.of("Undo"), buttonTexts(confirmed));
            assertTrue(confirmed.stateVisible());
            assertEquals("To fix", confirmed.stateText());
            assertEquals(List.of("Undo"), buttonTexts(dismissed));
            assertEquals("Won't fix", dismissed.stateText());
        });
    }

    @Test
    void sentIsShownAsStateWithoutPretendingAReply() {
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.SENT), new Recording());

        onEdt(() -> {
            assertTrue(card.stateVisible());
            assertEquals("Sent", card.stateText());
            // no invented reply: the thread shows exactly the finding's own messages
            assertEquals(List.of(FIRST_MESSAGE), card.threadLines());
            assertEquals(List.of("Confirm Fix", "Won't fix", "Challenge"), buttonTexts(card));
        });
    }

    @Test
    void driftHintIsShownOnlyWhenGiven() {
        FindingInlayCard plain = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), new Recording());
        FindingInlayCard drifted = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), new Recording(),
                Optional.of(ReviewTabModel.DRIFT_HINT));

        onEdt(() -> {
            assertFalse(plain.driftShowing());
            assertTrue(drifted.driftShowing());
            assertEquals(ReviewTabModel.DRIFT_HINT, drifted.driftText());
        });
    }

    @Test
    void headerAuthorAndAgeComeFromTheFindingAndTheInjectedClock() {
        ReviewAnnotation withTwoMessages = finding(Triage.PROPOSED, AnnotationStatus.OPEN)
                .withReply(new ReviewAnnotation.Message("You", NOW.minus(Duration.ofMinutes(5)), "Why here?"));
        FindingInlayCard card = card(withTwoMessages, new Recording());

        onEdt(() -> {
            assertEquals("Leak", headerText(card));
            assertEquals("reviewer · " + AGO_2H, metaText(card));
            assertEquals(List.of(FIRST_MESSAGE, "You · 5m ago: Why here?"), card.threadLines());
        });
    }

    // ---- age formatting -------------------------------------------------------

    @Test
    void relativeAgeIsDeterministicAndClamped() {
        assertEquals("now", FindingInlayCard.age(NOW, NOW));
        assertEquals("now", FindingInlayCard.age(NOW.plusSeconds(30), NOW)); // clock skew never shows a negative age
        assertEquals("5m ago", FindingInlayCard.age(NOW.minus(Duration.ofMinutes(5)), NOW));
        assertEquals("2h ago", FindingInlayCard.age(NOW.minus(Duration.ofHours(2)), NOW));
        assertEquals("3d ago", FindingInlayCard.age(NOW.minus(Duration.ofDays(3)), NOW));
    }

    // ---- actions, Enter and the progress contract -------------------------------

    @Test
    void aClickDisablesControlsAndShowsProgressBeforeTheCallbackRuns() {
        Recording owner = new Recording();
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), owner);

        onEdt(() -> button(card, "Confirm Fix").doClick());

        assertEquals(List.of("confirmFix"), owner.calls);
        assertEquals(List.of(true), owner.busyAtCall, "the callback must see the card already busy");
        assertEquals(List.of(true), owner.progressAtCall, "progress must show before the callback runs");
        onEdt(() -> {
            assertTrue(card.isBusy());
            assertTrue(card.progressVisible());
            assertFalse(button(card, "Confirm Fix").isEnabled());
            assertFalse(commentField(card).isEnabled());
        });

        onEdt(card::complete);
        onEdt(() -> {
            assertFalse(card.isBusy());
            assertFalse(card.progressVisible());
            assertTrue(button(card, "Confirm Fix").isEnabled());
            assertTrue(commentField(card).isEnabled());
        });

        onEdt(card::complete); // idempotent: a second completion changes nothing
        onEdt(() -> assertTrue(button(card, "Confirm Fix").isEnabled()));
    }

    @Test
    void aRefusedOrFailedCompletionClearsProgressToo() {
        Recording owner = new Recording();
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), owner);
        onEdt(() -> button(card, "Won't fix").doClick());

        onEdt(card::complete); // the owner reports a refusal or failure the same way as success

        onEdt(() -> {
            assertEquals(List.of("dismiss"), owner.calls);
            assertFalse(card.isBusy());
            assertFalse(card.progressVisible());
            assertTrue(button(card, "Won't fix").isEnabled());
        });
    }

    @Test
    void enterSubmitsTheCommentThroughTheCallbackOnly() {
        Recording owner = new Recording();
        FindingInlayCard card = card(finding(Triage.CONFIRMED, AnnotationStatus.OPEN), owner);

        onEdt(() -> {
            commentField(card).setText("please fix");
            commentField(card).postActionEvent();
        });

        assertEquals(List.of("comment:please fix"), owner.calls);
        assertEquals(List.of(true), owner.busyAtCall);
        onEdt(card::complete);
        onEdt(() -> assertTrue(commentField(card).isEnabled()));
    }

    @Test
    void aSyncThrowingCallbackRestoresTheCardAndPropagates() {
        Recording owner = new Recording() {
            @Override public void confirmFix() {
                record("confirmFix");
                throw new IllegalStateException("sync boom");
            }
        };
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), owner);

        IllegalStateException[] thrown = new IllegalStateException[1];
        onEdt(() -> {
            try {
                button(card, "Confirm Fix").doClick();
            } catch (IllegalStateException e) {
                thrown[0] = e;
            }
        });

        assertNotNull(thrown[0], "the synchronous throw must propagate, never be swallowed");
        assertEquals("sync boom", thrown[0].getMessage());
        assertEquals(List.of("confirmFix"), owner.calls);
        assertEquals(List.of(true), owner.busyAtCall, "the callback still sees the card already busy");
        onEdt(() -> {
            assertFalse(card.isBusy(), "no async owner exists to call complete(), so the card must restore itself");
            assertFalse(card.progressVisible());
            assertTrue(button(card, "Confirm Fix").isEnabled());
            assertTrue(commentField(card).isEnabled());
        });
    }

    @Test
    void aBlankCommentSubmitsNothing() {
        Recording owner = new Recording();
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), owner);

        onEdt(() -> {
            commentField(card).setText("   ");
            commentField(card).postActionEvent();
        });

        assertTrue(owner.calls.isEmpty());
        onEdt(() -> assertFalse(card.isBusy()));
    }

    @Test
    void disposalRemovesProgressAndALateCompletionChangesNothing() {
        Recording owner = new Recording();
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), owner);
        onEdt(() -> button(card, "Confirm Fix").doClick());
        onEdt(() -> assertTrue(card.progressVisible()));

        onEdt(card::dispose);

        onEdt(() -> {
            assertEquals(List.of("confirmFix"), owner.calls);
            assertFalse(card.isBusy());
            assertFalse(card.progressVisible());
            assertFalse(button(card, "Confirm Fix").isEnabled());
            assertFalse(commentField(card).isEnabled());
        });

        onEdt(card::complete); // the async work finished after the inlay went away
        onEdt(() -> {
            assertFalse(card.progressVisible());
            assertFalse(button(card, "Confirm Fix").isEnabled());
            assertFalse(commentField(card).isEnabled());
        });
    }

    @Test
    void updateRebuildsStateThreadAndActionsWithoutLosingTheBusyContract() {
        Recording owner = new Recording();
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), owner);
        onEdt(() -> button(card, "Confirm Fix").doClick());

        ReviewAnnotation next = finding(Triage.CONFIRMED, AnnotationStatus.SENT)
                .withReply(new ReviewAnnotation.Message("You", NOW, "on it"));

        onEdt(() -> card.update(next));

        onEdt(() -> {
            assertEquals("Sent", card.stateText());
            assertEquals(List.of("Undo"), buttonTexts(card));
            assertEquals(List.of(FIRST_MESSAGE, "You · now: on it"), card.threadLines());
            assertTrue(card.isBusy(), "a rebuild during an in-flight action keeps the card busy");
            assertFalse(button(card, "Undo").isEnabled());
        });

        onEdt(card::complete);
        onEdt(() -> assertTrue(button(card, "Undo").isEnabled()));
    }

    // ---- threading -------------------------------------------------------------

    @Test
    void constructionAndMutationAssertTheEdt() {
        assumeFalse(EventQueue.isDispatchThread(), "this test needs a non-EDT thread");

        ReviewAnnotation finding = finding(Triage.PROPOSED, AnnotationStatus.OPEN);
        assertThrows(IllegalStateException.class,
                () -> new FindingInlayCard(finding, Optional.empty(), clock(), new Recording()));

        FindingInlayCard card = card(finding, new Recording());
        assertThrows(IllegalStateException.class, () -> card.update(finding));
        assertThrows(IllegalStateException.class, card::complete);
        assertThrows(IllegalStateException.class, card::dispose);
    }

    // ---- Swing plumbing ----------------------------------------------------------

    /** Runs on the EDT: the card is a Swing component, so its state is read where it is mutated. */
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

    private static List<Component> all(Component root) {
        List<Component> out = new ArrayList<>();
        out.add(root);
        if (root instanceof Container container) {
            for (Component child : container.getComponents()) {
                out.addAll(all(child));
            }
        }
        return out;
    }

    private static JButton button(FindingInlayCard card, String text) {
        return all(card).stream()
                .filter(c -> c instanceof JButton && text.equals(((JButton) c).getText()))
                .map(c -> (JButton) c)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no button " + text));
    }

    private static List<String> buttonTexts(FindingInlayCard card) {
        return all(card).stream()
                .filter(c -> c instanceof JButton)
                .map(c -> ((JButton) c).getText())
                .toList();
    }

    private static JTextField commentField(FindingInlayCard card) {
        return (JTextField) all(card).stream()
                .filter(c -> c instanceof JTextField)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no comment field"));
    }

    private static String headerText(FindingInlayCard card) {
        return card.headerText();
    }

    private static String metaText(FindingInlayCard card) {
        return card.metaText();
    }

    // ---- geometry: wrapping, selection, alignment ------------------------------

    /**
     * A wrap width makes the card's text blocks wrap at it: the preferred
     * width stays at the assigned width and a long text's preferred height
     * grows beyond the single line a fresh text area reports — the wrapped
     * height is what the inlay must reserve, and the truncation was its
     * absence.
     */
    @Test
    void aWrapWidthWrapsTheTextBlocksAtIt() {
        ReviewAnnotation longFinding = new ReviewAnnotation(
                "s1", "f1", "src/A.java", "n3", "n3",
                Severity.BLOCKING, Confidence.HIGH,
                Optional.of("This title is long enough that wrapping it at two hundred pixels "
                        + "must take more than one line, otherwise the card truncates"), "reviewer",
                NOW.minus(Duration.ofHours(2)), List.of(), Optional.empty(), Optional.empty(),
                List.of(), thread("reviewer", "A message long enough that wrapping it at two "
                + "hundred pixels must take more than one line, otherwise the card truncates."),
                Optional.empty(), AnnotationStatus.OPEN,
                Optional.empty(), false, Triage.PROPOSED, Optional.empty());
        FindingInlayCard card = card(longFinding, new Recording());

        onEdt(() -> {
            int unwrappedHeight = card.blockHeights().stream().mapToInt(Integer::intValue).sum();
            card.setWrapWidth(200);
            int wrappedHeight = card.blockHeights().stream().mapToInt(Integer::intValue).sum();
            assertTrue(wrappedHeight > unwrappedHeight,
                    "a long text wraps to a taller block at 200px");
            for (java.awt.Dimension preferred : blockPreferredSizes(card)) {
                assertTrue(preferred.width <= 200, "blocks wrap at, never exceed, the assigned width");
            }
        });
    }

    /** The text blocks are the IDE's HTML panes: selectable for copy-paste but never editable. */
    @Test
    void textBlocksAreSelectableAndNotEditable() {
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), new Recording());

        onEdt(() -> {
            List<javax.swing.JEditorPane> panes = all(card).stream()
                    .filter(c -> c instanceof javax.swing.JEditorPane)
                    .map(c -> (javax.swing.JEditorPane) c)
                    .toList();
            assertTrue(panes.size() >= 2, "title and body are text blocks");
            for (javax.swing.JEditorPane pane : panes) {
                assertFalse(pane.isEditable(), "the reviewer copies, never edits, the card's words");
                assertTrue(pane.isEnabled(), "a disabled pane cannot be selected from");
            }
        });
    }

    /**
     * The actions are links in a row under the comment box, left-aligned
     * with it — the shape of a review thread's own Reply/Resolve footer —
     * never buttons floated to the card's right edge.
     */
    @Test
    void actionsAreLinksInARowUnderTheCommentBox() {
        FindingInlayCard card = card(finding(Triage.PROPOSED, AnnotationStatus.OPEN), new Recording());

        onEdt(() -> {
            JButton agree = button(card, "Confirm Fix");
            assertTrue(agree instanceof com.intellij.ui.components.ActionLink, "triage actions are links");
            java.awt.Container row = agree.getParent();
            assertTrue(row.getLayout() instanceof java.awt.FlowLayout flow
                    && flow.getAlignment() == java.awt.FlowLayout.LEADING, "the actions row leads left");
            java.awt.Container footer = row.getParent();
            List<Component> children = List.of(footer.getComponents());
            assertTrue(children.indexOf(commentField(card)) < children.indexOf(row),
                    "the comment box sits above the actions");
        });
    }

    private static List<java.awt.Dimension> blockPreferredSizes(FindingInlayCard card) {
        return all(card).stream()
                .filter(c -> c instanceof javax.swing.JEditorPane)
                .map(c -> ((javax.swing.JEditorPane) c).getPreferredSize())
                .toList();
    }
}
