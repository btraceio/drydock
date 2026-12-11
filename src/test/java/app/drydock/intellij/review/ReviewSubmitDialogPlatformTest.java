package app.drydock.intellij.review;

import app.drydock.github.GitHubReviewRequest.Event;
import app.drydock.git.UnifiedDiff;
import app.drydock.git.UnifiedDiff.Line;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.SubmitPlan;
import app.drydock.review.Triage;
import com.intellij.openapi.util.Disposer;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;

/** The submit dialog over a real plan and a fake post: Submit's rules, the rewording, and the post's outcomes. */
public class ReviewSubmitDialogPlatformTest extends BasePlatformTestCase {

    private static final UnifiedDiff DIFF = new UnifiedDiff(List.of(new UnifiedDiff.FileDiff("src/A.java", "M", 1, 0,
            false, false, List.of(new UnifiedDiff.Hunk("@@ -1,1 +1,2 @@", List.of(
                    new Line(Line.Kind.CONTEXT, OptionalInt.of(1), OptionalInt.of(1), "a"),
                    new Line(Line.Kind.ADD, OptionalInt.empty(), OptionalInt.of(2), "b")))))));

    private final List<String> posts = new ArrayList<>();
    private CompletableFuture<Optional<String>> answer = new CompletableFuture<>();

    private SubmitPlan plan() {
        ReviewAnnotation finding = ReviewAnnotation.human("rs_1", "src/A.java", "n2", "n2",
                new ReviewAnnotation.Message("You", Instant.EPOCH, "Rename b.")).withTriage(Triage.CONFIRMED)
                .withPostToPr(true);
        return SubmitPlan.of(List.of(finding), List.of(), PrSubmission.diffIndex(DIFF, "this diff"));
    }

    private ReviewSubmitDialog dialog(Optional<String> unavailable) {
        return new ReviewSubmitDialog(getProject(), 7, plan(), unavailable, "", 0, false, (plan, edited, overridden, event, summary) -> {
            posts.add(event + " " + summary + " " + edited.values() + (overridden.isEmpty() ? "" : " in body " + overridden.size()));
            return answer;
        });
    }

    public void testARefusedFindingTickedForTheBodyIsSentWithThePost() {
        ReviewAnnotation offDiff = ReviewAnnotation.human("rs_1", "src/A.java", "n5", "n5",
                new ReviewAnnotation.Message("You", Instant.EPOCH, "Gone line.")).withTriage(Triage.CONFIRMED)
                .withPostToPr(true);
        SubmitPlan refusing = SubmitPlan.of(List.of(offDiff), List.of(), PrSubmission.diffIndex(DIFF,
                "the PR's current head"));
        assertEquals("the fixture's finding is refused", 1, refusing.refusals().size());
        List<Set<ReviewAnnotation.Key>> sent = new ArrayList<>();
        ReviewSubmitDialog dialog = new ReviewSubmitDialog(getProject(), 7, refusing, Optional.empty(), "", 0, false,
                (plan, edited, overridden, event, summary) -> {
                    sent.add(overridden);
                    return answer;
                });
        try {
            assertEquals(1, dialog.overrides.size());
            assertEquals(ReviewSubmitDialog.POST_IN_BODY, dialog.overrides.get(offDiff.key()).getText());
            assertTrue("unticked by default", dialog.overridden().isEmpty());
            dialog.overrides.get(offDiff.key()).setSelected(true);
            dialog.summary.setText("One note.");
            dialog.doOKAction();
            assertEquals(List.of(Set.of(offDiff.key())), sent);
        } finally {
            Disposer.dispose(dialog.getDisposable());
        }
    }

    public void testACommentReviewNeedsASummaryAndGhMustBeUsable() {
        ReviewSubmitDialog dialog = dialog(Optional.empty());
        try {
            assertEquals(Event.COMMENT, dialog.selectedEvent());
            assertFalse("a Comment review needs a summary", dialog.canSubmit());
            dialog.summary.setText("Looks fine.");
            assertTrue(dialog.canSubmit());
        } finally {
            Disposer.dispose(dialog.getDisposable());
        }
        ReviewSubmitDialog offline = dialog(Optional.of("gh is not authenticated"));
        try {
            offline.summary.setText("x");
            assertFalse(offline.canSubmit());
        } finally {
            Disposer.dispose(offline.getDisposable());
        }
    }

    public void testSubmitPostsTheRewordingAndARejectionStaysInTheDialog() {
        ReviewSubmitDialog dialog = dialog(Optional.empty());
        try {
            assertEquals(List.of("Rename b."), dialog.commentBodies());
            dialog.summary.setText("Two notes.");
            dialog.doOKAction();
            assertEquals(List.of("COMMENT Two notes. []"), posts);
            assertFalse("busy while posting", dialog.canSubmit());

            assertFalse("no cancel while the post runs: its outcome is shown here", dialog.cancelEnabled());
            dialog.doCancelAction();
            assertFalse("Esc is inert while posting", dialog.isDisposed());

            answer.complete(Optional.of("Validation Failed"));
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
            assertEquals("Validation Failed", dialog.error.getText());
            assertTrue(dialog.cancelEnabled());
            assertTrue(dialog.canSubmit());
            assertFalse(dialog.isDisposed());
        } finally {
            Disposer.dispose(dialog.getDisposable());
        }
    }

    public void testOnTheAuthorsOwnPullRequestOnlyACommentReviewCanBeSubmitted() {
        assertEquals(Event.COMMENT, ReviewSubmitDialog.preselected(Event.APPROVE, true));
        assertEquals(Event.APPROVE, ReviewSubmitDialog.preselected(Event.APPROVE, false));
        ReviewSubmitDialog dialog = new ReviewSubmitDialog(getProject(), 7, plan(), Optional.empty(), "", 0, true,
                (plan, edited, overridden, event, summary) -> answer);
        try {
            assertEquals(Event.COMMENT, dialog.selectedEvent());
            dialog.summary.setText("Notes for myself.");
            assertTrue(dialog.canSubmit());
        } finally {
            Disposer.dispose(dialog.getDisposable());
        }
    }

    public void testTheEventsAreNamedForTheReviewer() {
        assertEquals("Request changes", ReviewSubmitDialog.label(Event.REQUEST_CHANGES));
        assertEquals("Approve", ReviewSubmitDialog.label(Event.APPROVE));
    }

    public void testSubmitIsNamedForTheVerdictAndTheSummarySaysWhetherItIsNeeded() {
        assertEquals("Submit Comment", ReviewSubmitDialog.submitText(Event.COMMENT));
        assertEquals("Submit Approval", ReviewSubmitDialog.submitText(Event.APPROVE));
        assertEquals("Request Changes", ReviewSubmitDialog.submitText(Event.REQUEST_CHANGES));
        for (Event event : Event.values()) {
            assertFalse(ReviewSubmitDialog.description(event).isBlank());
        }
        ReviewSubmitDialog dialog = dialog(Optional.empty());
        try {
            assertEquals("a missing summary is asked for beside the field, not as an error",
                    ReviewSubmitDialog.SUMMARY_NEEDED, dialog.summaryHint.getText());
            assertEquals("", dialog.error.getText());
            assertFalse(dialog.error.isVisible());
            dialog.summary.setText("Looks fine.");
            assertEquals("", dialog.summaryHint.getText());
            assertSame(dialog.summary, dialog.getPreferredFocusedComponent());
        } finally {
            Disposer.dispose(dialog.getDisposable());
        }
    }

    public void testTheGroupTitlesCountWhatTheyHold() {
        assertEquals("1 inline comment", ReviewSubmitDialog.count(1, "inline comment", "inline comments"));
        assertEquals("3 inline comments", ReviewSubmitDialog.count(3, "inline comment", "inline comments"));
    }
}
