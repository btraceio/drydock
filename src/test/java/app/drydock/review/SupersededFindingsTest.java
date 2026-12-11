package app.drydock.review;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a regenerated review replaces, and what stays because a human put work into it. */
class SupersededFindingsTest {

    private static final Instant AT = Instant.parse("2026-12-11T10:00:00Z");

    private static ReviewAnnotation proposal(String id, String author) {
        return new ReviewAnnotation("rs_a", id, "src/Main.java", "n10", "n10",
                Severity.NIT, Confidence.HIGH, Optional.of("Title"), author, AT,
                List.of(), Optional.empty(), Optional.empty(), List.of(),
                List.of(new ReviewAnnotation.Message(author, AT, "body")),
                Optional.empty(), AnnotationStatus.OPEN, Optional.empty(), false,
                Triage.PROPOSED, Optional.empty());
    }

    private static List<String> ids(List<ReviewAnnotation> findings) {
        return SupersededFindings.of(findings, false).stream().map(ReviewAnnotation.Key::id).toList();
    }

    @Test
    void anUntouchedProposalOfTheReviewIsReplaced() {
        assertEquals(List.of("f1", "f2"), ids(List.of(proposal("f1", "Claude"), proposal("f2", "Claude"))));
    }

    @Test
    void aFindingTheReviewerDecidedOnStays() {
        assertEquals(List.of(), ids(List.of(
                proposal("confirmed", "Claude").withTriage(Triage.CONFIRMED),
                proposal("dismissed", "Claude").withTriage(Triage.DISMISSED))));
    }

    @Test
    void aFindingThatLeftTheWorkbenchStays() {
        assertEquals(List.of(), ids(List.of(
                proposal("sent", "Claude").withStatus(AnnotationStatus.SENT),
                proposal("fixed", "Claude").withStatus(AnnotationStatus.FIXED),
                proposal("posted", "Claude").withGithub(
                        new ReviewAnnotation.GitHubComment(7L, "https://example.invalid/c/7", false)))));
    }

    @Test
    void aFindingWithAQuestionInItsThreadStays() {
        assertEquals(List.of(), ids(List.of(proposal("asked", "Claude")
                .withReply(new ReviewAnnotation.Message("You", AT, "Is that so?")))));
    }

    @Test
    void theReviewersOwnCommentStays() {
        ReviewAnnotation own = ReviewAnnotation.human("rs_a", "src/Main.java", "n10", "n10",
                new ReviewAnnotation.Message("You", AT, "why?"));
        assertEquals(List.of(), ids(List.of(own)));
    }

    @Test
    void anotherReviewsFindingsStay() {
        List<ReviewAnnotation> both = List.of(proposal("f1", "Claude"), proposal("s1", ReviewAnnotation.SPHINX_AUTHOR));
        assertEquals(List.of("f1"), ids(both));
        assertEquals(List.of("s1"), SupersededFindings.of(both, true).stream().map(ReviewAnnotation.Key::id).toList());
    }
}
