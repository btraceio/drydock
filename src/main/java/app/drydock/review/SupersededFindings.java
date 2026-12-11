package app.drydock.review;

import java.util.List;
import java.util.Objects;

/**
 * The findings a regenerated review replaces: what the workbench's Refresh
 * drops before it asks the agent for the review again.
 *
 * <p>A finding carries no trace of the diff it was written against -- its
 * anchor is a line key, and a key that still exists after an edit may name
 * different code -- so staleness cannot be read off the finding. What can be
 * told is whose it is. A proposal of the review being run again that the
 * reviewer never touched is that run's output and nothing else: the new run
 * states it again if it still holds, and keeping it would show every
 * surviving finding twice. Everything a human put work into stays, and the
 * agent is told about it ({@code review_state} lists the settled findings so
 * they are not flagged again):</p>
 *
 * <ul>
 *   <li>a finding the reviewer decided on (confirmed or dismissed);</li>
 *   <li>one that left the workbench: sent to a session, addressed, resolved,
 *   fixed, or posted to the pull request;</li>
 *   <li>one whose thread has a message from anyone but its author -- the
 *   reviewer's question, or the agent's answer to it;</li>
 *   <li>the reviewer's own comments, which no agent run produces.</li>
 * </ul>
 *
 * <p>Pure.</p>
 */
public final class SupersededFindings {

    private SupersededFindings() {
    }

    /**
     * The keys of the findings in {@code findings} that a new run replaces.
     *
     * @param sphinxReview whether the review being run again is Sphinx's:
     *                     its run replaces the findings Sphinx authored and
     *                     no others, and a section or tour review never
     *                     replaces Sphinx's
     */
    public static List<ReviewAnnotation.Key> of(List<ReviewAnnotation> findings, boolean sphinxReview) {
        Objects.requireNonNull(findings, "findings");
        return findings.stream()
                .filter(finding -> ReviewAnnotation.SPHINX_AUTHOR.equals(finding.author()) == sphinxReview)
                .filter(SupersededFindings::untouched)
                .map(ReviewAnnotation::key)
                .toList();
    }

    private static boolean untouched(ReviewAnnotation finding) {
        return finding.triage() == Triage.PROPOSED
                && finding.status() == AnnotationStatus.OPEN
                && finding.github().isEmpty()
                && finding.thread().stream().allMatch(message -> message.author().equals(finding.author()));
    }
}
