package app.drydock.intellij.review;

import app.drydock.intellij.review.workbench.model.OutboxModel;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.Triage;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.components.ActionLink;
import com.intellij.util.ui.UIUtil;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * The outbox dock over fake actions: the disabled reasons, the busy states and
 * outcomes, the tabs, the collapsed bar's quick actions and an item's place.
 */
public class ReviewWorkbenchOutboxPlatformTest extends BasePlatformTestCase {

    private final List<String> sent = new ArrayList<>();
    private CompletableFuture<Optional<String>> next = new CompletableFuture<>();

    @Override
    protected void tearDown() throws Exception {
        try {
            PropertiesComponent.getInstance().unsetValue(ReviewWorkbenchOutbox.OPEN_KEY);
        } finally {
            super.tearDown();
        }
    }

    private ReviewWorkbenchOutbox outbox() {
        return new ReviewWorkbenchOutbox(() -> {
            sent.add("send");
            return next;
        });
    }

    private static ReviewAnnotation comment(String key, String text) {
        return ReviewAnnotation.human("rs_1", "src/A.java", key, key, new ReviewAnnotation.Message("You", Instant.EPOCH, text));
    }

    /** An agent's finding: authored, never deletable. */
    private static ReviewAnnotation agentFinding() {
        return new ReviewAnnotation("rs_1", "f1", "src/A.java", "n3", "n3",
                app.drydock.review.Severity.BLOCKING, app.drydock.review.Confidence.HIGH,
                Optional.of("Agent title"), "Claude", Instant.EPOCH, List.of(), Optional.empty(),
                Optional.empty(), List.of(), List.of(new ReviewAnnotation.Message("Claude", Instant.EPOCH, "body")),
                Optional.empty(), app.drydock.review.AnnotationStatus.OPEN, Optional.empty(), false,
                Triage.PROPOSED, Optional.empty());
    }

    public void testWithoutASessionTheButtonIsOffAndSaysWhy() {
        ReviewWorkbenchOutbox outbox = outbox();
        outbox.render(OutboxModel.snapshot(List.of(comment("n5", "Rename it.")), false));
        assertFalse(outbox.send.isEnabled());
        assertFalse(outbox.quickSend.isEnabled());
        assertEquals(ReviewWorkbenchOutbox.NO_SESSION, outbox.reason.getText());

        outbox.render(OutboxModel.snapshot(List.of(), true));
        assertFalse("nothing to send", outbox.send.isEnabled());
        assertEquals(ReviewWorkbenchOutbox.SEND, outbox.send.getText());
        assertEquals("", outbox.reason.getText());
    }

    public void testASendIsBusyUntilItCompletesAndShowsItsOutcome() {
        ReviewWorkbenchOutbox outbox = outbox();
        outbox.render(OutboxModel.snapshot(List.of(comment("n5", "Rename it.")), true));
        assertEquals("Send 1 to Session", outbox.quickSend.getText());
        outbox.quickSend.doClick();
        assertEquals(List.of("send"), sent);
        assertEquals(ReviewWorkbenchOutbox.SENDING, outbox.send.getText());
        assertFalse(outbox.send.isEnabled());

        outbox.send.doClick();
        assertEquals("a running send is not started twice", List.of("send"), sent);

        next.complete(Optional.of("Sent to the agent."));
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertEquals("Send 1 to Session", outbox.send.getText());
        assertEquals("Sent to the agent.", outbox.notice.getText());
    }

    public void testFixesLandOnShowsInAPullRequestReviewAndPassesTheChoiceOn() {
        List<Boolean> chosen = new ArrayList<>();
        ReviewWorkbenchOutbox outbox = new ReviewWorkbenchOutbox(new ReviewWorkbenchOutbox.Actions() {
            @Override public CompletableFuture<Optional<String>> send() { return next; }
            @Override public void fixesLandOn(boolean stackedSubPr) { chosen.add(stackedSubPr); }
        });
        outbox.render(OutboxModel.snapshot(List.of(), true, false));
        assertFalse("a local review has no choice", outbox.stackedSubPr.getParent().getParent().isVisible());

        outbox.render(OutboxModel.snapshot(List.of(), true, true).withStackedSubPr(true));
        assertTrue(outbox.stackedSubPr.getParent().getParent().isVisible());
        assertTrue(outbox.stackedSubPr.isSelected());
        outbox.sameBranch.doClick();
        assertEquals(List.of(false), chosen);
    }

    public void testThePrLaneShowsInAPullRequestReviewAndIsBusyWhileItChecks() {
        CompletableFuture<Optional<String>> opened = new CompletableFuture<>();
        List<String> asked = new ArrayList<>();
        ReviewWorkbenchOutbox outbox = new ReviewWorkbenchOutbox(new ReviewWorkbenchOutbox.Actions() {
            @Override public CompletableFuture<Optional<String>> send() { return next; }
            @Override public CompletableFuture<Optional<String>> submitReview() { asked.add("submit"); return opened; }
        });
        outbox.render(OutboxModel.snapshot(List.of(), true, false));
        outbox.showPrTab(true);
        assertFalse("a local review has no Pull request tab", outbox.prTabShown());
        assertFalse("nor its quick action", outbox.quickPost.isVisible());

        ReviewAnnotation forPr = comment("n5", "Rename it.").withTriage(Triage.CONFIRMED).withPostToPr(true);
        outbox.render(OutboxModel.snapshot(List.of(forPr), true, true));
        outbox.showPrTab(true);
        assertTrue(outbox.prTabShown());
        assertTrue("showing a tab opens the dock", outbox.isOpen());
        assertEquals("1 comment to post", ReviewWorkbenchOutbox.prCountsText(OutboxModel.snapshot(List.of(forPr), true, true)));
        outbox.submitReview.doClick();
        assertEquals(List.of("submit"), asked);
        assertEquals(ReviewWorkbenchOutbox.CHECKING, outbox.submitReview.getText());
        assertFalse(outbox.submitReview.isEnabled());
        assertFalse(outbox.quickPost.isEnabled());

        opened.complete(Optional.of("gh is not installed"));
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertEquals(ReviewWorkbenchOutbox.SUBMIT_REVIEW, outbox.submitReview.getText());
        assertEquals("gh is not installed", outbox.prNotice.getText());
        assertEquals("the outcome also shows on the bar", "gh is not installed", outbox.notice.getText());
    }

    public void testTheTabsCountTheirLanesAndAPullRequestTabShowsOnlyInAPrReview() {
        ReviewAnnotation forPr = comment("n5", "Rename it.").withTriage(Triage.CONFIRMED).withPostToPr(true);
        ReviewAnnotation toFix = comment("n7", "Fix it.").withTriage(Triage.CONFIRMED);
        OutboxModel.Snapshot pr = OutboxModel.snapshot(List.of(forPr), true, true);
        assertEquals("Pull request (1)", ReviewWorkbenchOutbox.tabLabel(true, pr));
        assertEquals(1, pr.forPr().size());
        assertEquals("Session (1)", ReviewWorkbenchOutbox.tabLabel(false,
                OutboxModel.snapshot(List.of(comment("n5", "Rename it.")), true)));

        ReviewWorkbenchOutbox outbox = outbox();
        assertEquals("Pull request and Session", 2, outbox.tabActions.getChildActionsOrStubs().length);
        outbox.render(pr);
        outbox.showPrTab(true);
        assertTrue(outbox.prTabShown());

        outbox.render(OutboxModel.snapshot(List.of(toFix), true, false));
        assertFalse("a local review falls back to the Session tab", outbox.prTabShown());
    }

    public void testTheDockOpensAndCollapsesAndTheBarKeepsItsQuickActionsOnlyCollapsed() {
        ReviewWorkbenchOutbox outbox = outbox();
        outbox.render(OutboxModel.snapshot(List.of(comment("n5", "Rename it.")), true, true));
        assertFalse(outbox.isOpen());
        assertTrue(outbox.quickSend.getParent().isVisible());

        outbox.setOpen(true);
        assertTrue(PropertiesComponent.getInstance().getBoolean(ReviewWorkbenchOutbox.OPEN_KEY, false));
        assertFalse("open, the actions sit beside the list", outbox.quickSend.getParent().isVisible());
        outbox.setOpen(false);
        assertTrue(outbox.quickSend.getParent().isVisible());
    }

    public void testInAPrReviewEachItemCanMoveToTheOtherLane() {
        List<String> routed = new ArrayList<>();
        CompletableFuture<Optional<String>> moved = new CompletableFuture<>();
        ReviewWorkbenchOutbox outbox = new ReviewWorkbenchOutbox(new ReviewWorkbenchOutbox.Actions() {
            @Override public CompletableFuture<Optional<String>> send() { return next; }
            @Override public CompletableFuture<Optional<String>> route(ReviewAnnotation finding, boolean toPr) {
                routed.add(finding.id() + (toPr ? "->pr" : "->session"));
                return moved;
            }
        });
        ReviewAnnotation forPr = comment("n5", "Rename it.").withTriage(Triage.CONFIRMED).withPostToPr(true);
        ReviewAnnotation toFix = comment("n7", "Fix it.").withTriage(Triage.CONFIRMED).withPostToPr(false);

        outbox.render(OutboxModel.snapshot(List.of(forPr, toFix), true, true));
        outbox.showPrTab(true);
        ActionLink toSession = link(outbox, ReviewWorkbenchOutbox.TO_SESSION);
        toSession.doClick();
        assertEquals(List.of(forPr.id() + "->session"), routed);
        assertFalse("off while the move runs", toSession.isEnabled());
        moved.complete(Optional.of("gone"));
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertTrue(toSession.isEnabled());
        assertEquals("gone", outbox.notice.getText());

        outbox.showPrTab(false);
        link(outbox, ReviewWorkbenchOutbox.TO_PR).doClick();
        assertEquals(List.of(forPr.id() + "->session", toFix.id() + "->pr"), routed);

        outbox.render(OutboxModel.snapshot(List.of(toFix), true, false));
        assertTrue("a local review has one lane, nothing to move to",
                UIUtil.findComponentsOfType(outbox, ActionLink.class).stream()
                        .noneMatch(candidate -> ReviewWorkbenchOutbox.TO_PR.equals(candidate.getText())
                                || ReviewWorkbenchOutbox.TO_SESSION.equals(candidate.getText())));
    }

    public void testAMoveAndASendNeverOverlapAndAFailedMoveSaysWhy() {
        CompletableFuture<Optional<String>> moved = new CompletableFuture<>();
        ReviewWorkbenchOutbox outbox = new ReviewWorkbenchOutbox(new ReviewWorkbenchOutbox.Actions() {
            @Override public CompletableFuture<Optional<String>> send() { sent.add("send"); return next; }
            @Override public CompletableFuture<Optional<String>> route(ReviewAnnotation finding, boolean toPr) {
                return moved;
            }
        });
        ReviewAnnotation toFix = comment("n7", "Fix it.").withTriage(Triage.CONFIRMED).withPostToPr(false);
        outbox.render(OutboxModel.snapshot(List.of(toFix), true, true));
        outbox.setOpen(true);

        ActionLink toPr = link(outbox, ReviewWorkbenchOutbox.TO_PR);
        toPr.doClick();
        assertFalse("a move in flight holds the send back", outbox.send.isEnabled());
        outbox.send.doClick();
        assertEquals("no send while the lane is changing", List.of(), sent);

        moved.completeExceptionally(new IllegalStateException("store closed"));
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertTrue(toPr.isEnabled());
        assertTrue(outbox.send.isEnabled());
        assertEquals("Could not move it: store closed", outbox.notice.getText());

        outbox.send.doClick();
        assertEquals(List.of("send"), sent);
        assertFalse("no move while a send reads the lanes", toPr.isEnabled());
        next.complete(Optional.empty());
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertTrue(toPr.isEnabled());
    }

    public void testOwnDraftCommentsOfferEditAndDeleteAndAgentFindingsDoNot() {
        ReviewWorkbenchOutbox outbox = outbox();
        ReviewAnnotation agents = agentFinding();
        outbox.render(OutboxModel.snapshot(List.of(comment("n5", "Rename it."), agents), false));
        outbox.setOpen(true);
        assertEquals(1, links(outbox, ReviewWorkbenchOutbox.EDIT).size());
        assertEquals(1, links(outbox, ReviewWorkbenchOutbox.DELETE).size());

        outbox.render(OutboxModel.snapshot(List.of(agents), false));
        assertEquals("only the reviewer's own comment edits and deletes",
                List.of(), links(outbox, ReviewWorkbenchOutbox.EDIT));
        assertEquals(List.of(), links(outbox, ReviewWorkbenchOutbox.DELETE));
    }

    public void testADeleteIsBusyUntilItCompletesAndHoldsTheSendBack() {
        CompletableFuture<Optional<String>> deleted = new CompletableFuture<>();
        List<String> asked = new ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger asks = new java.util.concurrent.atomic.AtomicInteger();
        ReviewAnnotation named = comment("n5", "Rename it.");
        ReviewWorkbenchOutbox outbox = new ReviewWorkbenchOutbox(new ReviewWorkbenchOutbox.Actions() {
            @Override public CompletableFuture<Optional<String>> send() { sent.add("send"); return next; }
            @Override public CompletableFuture<Optional<String>> delete(ReviewAnnotation finding) {
                asked.add(finding == named ? "n5" : "other");
                // The first delete stays pending; a second one (after the failed first) is done at once.
                return asks.getAndIncrement() == 0 ? deleted
                        : CompletableFuture.completedFuture(Optional.empty());
            }
        });
        outbox.render(OutboxModel.snapshot(List.of(named), true));
        outbox.setOpen(true);

        ActionLink delete = link(outbox, ReviewWorkbenchOutbox.DELETE);
        delete.doClick();
        assertEquals("the comment the row names", List.of("n5"), asked);
        assertFalse("off while the delete runs", delete.isEnabled());
        assertFalse("a delete in flight holds the send back", outbox.send.isEnabled());
        outbox.send.doClick();
        assertEquals("no send while the lanes change", List.of(), sent);

        deleted.completeExceptionally(new IllegalStateException("store closed"));
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertTrue(delete.isEnabled());
        assertTrue(outbox.send.isEnabled());
        assertEquals("Could not delete it: store closed", outbox.notice.getText());

        delete.doClick();
        deleted.complete(Optional.empty());
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertTrue("a deleted comment is gone: nothing to say", outbox.notice.getText().isEmpty());
    }

    public void testADeleteInFlightStaysBusyAcrossARowReRender() {
        CompletableFuture<Optional<String>> deleted = new CompletableFuture<>();
        ReviewAnnotation named = comment("n5", "Rename it.");
        ReviewWorkbenchOutbox outbox = new ReviewWorkbenchOutbox(new ReviewWorkbenchOutbox.Actions() {
            @Override public CompletableFuture<Optional<String>> send() { sent.add("send"); return next; }
            @Override public CompletableFuture<Optional<String>> delete(ReviewAnnotation finding) {
                return deleted;
            }
        });
        outbox.render(OutboxModel.snapshot(List.of(named), true));
        outbox.setOpen(true);
        link(outbox, ReviewWorkbenchOutbox.DELETE).doClick();
        assertFalse(outbox.send.isEnabled());

        // The delete lands: the store change re-renders the rows (the snapshot differs) with
        // a brand-new link object. The busy state is keyed by the comment, so the replacement
        // link is off too.
        outbox.render(OutboxModel.snapshot(List.of(named, agentFinding()), true));
        assertFalse("the replacement link is busy while its comment's delete runs",
                link(outbox, ReviewWorkbenchOutbox.DELETE).isEnabled());
        outbox.send.doClick();
        assertEquals("no send while the lanes change", List.of(), sent);

        deleted.complete(Optional.empty());
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertTrue(link(outbox, ReviewWorkbenchOutbox.DELETE).isEnabled());
        assertTrue(outbox.send.isEnabled());
    }

    public void testADeleteThatCouldNotDeleteSaysWhy() {
        ReviewWorkbenchOutbox outbox = new ReviewWorkbenchOutbox(new ReviewWorkbenchOutbox.Actions() {
            @Override public CompletableFuture<Optional<String>> send() { return next; }
            @Override public CompletableFuture<Optional<String>> delete(ReviewAnnotation finding) {
                return CompletableFuture.completedFuture(Optional.of(ReviewTabProvider.NOT_DELETED));
            }
        });
        outbox.render(OutboxModel.snapshot(List.of(comment("n5", "Rename it.")), false));
        outbox.setOpen(true);
        link(outbox, ReviewWorkbenchOutbox.DELETE).doClick();
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertEquals("the wiring's refusal is said", ReviewTabProvider.NOT_DELETED, outbox.notice.getText());
    }

    public void testAnEditHandsTheFindingOverAndARefusalSaysWhy() {
        List<String> asked = new ArrayList<>();
        ReviewWorkbenchOutbox outbox = new ReviewWorkbenchOutbox(new ReviewWorkbenchOutbox.Actions() {
            @Override public CompletableFuture<Optional<String>> send() { return next; }
            @Override public Optional<String> edit(ReviewAnnotation finding) {
                asked.add(finding.id());
                return asked.size() == 1 ? Optional.empty() : Optional.of("Not now.");
            }
        });
        ReviewAnnotation first = comment("n5", "Rename it.");
        outbox.render(OutboxModel.snapshot(List.of(first), false));
        outbox.setOpen(true);
        link(outbox, ReviewWorkbenchOutbox.EDIT).doClick();
        assertEquals("the comment the row names", List.of(first.id()), asked);
        assertEquals("an accepted edit opens the composer in the diff", "", outbox.notice.getText());

        ReviewAnnotation second = comment("n7", "Fix it.");
        outbox.render(OutboxModel.snapshot(List.of(second), false));
        link(outbox, ReviewWorkbenchOutbox.EDIT).doClick();
        assertEquals("a refusal is said where the row's actions are", "Not now.", outbox.notice.getText());
    }

    /** The links labelled {@code text} in the dock's rows. */
    private static List<ActionLink> links(ReviewWorkbenchOutbox outbox, String text) {
        return UIUtil.findComponentsOfType(outbox, ActionLink.class).stream()
                .filter(candidate -> text.equals(candidate.getText()))
                .toList();
    }

    /** The one link labelled {@code text} in the dock's rows. */
    private static ActionLink link(ReviewWorkbenchOutbox outbox, String text) {
        List<ActionLink> found = UIUtil.findComponentsOfType(outbox, ActionLink.class).stream()
                .filter(candidate -> text.equals(candidate.getText()))
                .toList();
        assertEquals(text, 1, found.size());
        return found.get(0);
    }

    public void testAnItemsPlaceNamesItsLineOrTheWholeChange() {
        assertEquals("src/A.java:5", ReviewWorkbenchOutbox.place(comment("n5", "Rename it.")));
        assertEquals("src/A.java:9 (removed)", ReviewWorkbenchOutbox.place(comment("o9", "Gone.")));
        assertEquals("the whole change", ReviewWorkbenchOutbox.place(ReviewAnnotation.human("rs_1", "", "", "",
                new ReviewAnnotation.Message("You", Instant.EPOCH, "Split this PR."))));
    }
}
