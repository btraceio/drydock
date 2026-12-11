package app.drydock.intellij.review.workbench.model;

import app.drydock.intellij.review.ReviewTriageActions;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.Triage;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * The outbox's session lane (spec §8), pure: what Send to Session would
 * hand the bound session. In local mode that is every pending decision --
 * unresolved, CONFIRMED or DISMISSED, not yet SENT -- the confirmed ones
 * to fix, the dismissed ones as a no-action list. In a pull request review
 * the confirmed findings meant for the PR wait for the PR lane instead, and
 * are only counted here. Membership is
 * {@link ReviewTriageActions#forSession}, the send's own rule, so the lane
 * never lists what the send would leave out.
 */
public final class OutboxModel {

    /** The author a human's messages carry. */
    static final String HUMAN = "You";

    private OutboxModel() {
    }

    /** One finding to fix; {@code commented} when it carries the reviewer's own comment for the agent. */
    public record Item(ReviewAnnotation finding, boolean commented) {
        public Item {
            Objects.requireNonNull(finding, "finding");
        }
    }

    /**
     * The lane: the findings to fix in review order, how many dismissed
     * findings go along as no-action, whether a session is bound to receive
     * them, the pending findings that wait for the PR lane instead, whether
     * the review is a pull request review, and whether its fixes land on a
     * stacked sub-PR ("Fixes land on", a pull request review's choice).
     */
    public record Snapshot(List<Item> toFix, int dismissed, boolean sessionBound, List<Item> forPr,
                           boolean prMode, boolean stackedSubPr) {
        public static final Snapshot EMPTY = new Snapshot(List.of(), 0, false, List.of(), false, false);

        public Snapshot {
            toFix = List.copyOf(toFix);
            forPr = List.copyOf(forPr);
        }

        /** This lane with the fixes landing on a stacked sub-PR when {@code stacked} (a pull request review only). */
        public Snapshot withStackedSubPr(boolean stacked) {
            return new Snapshot(toFix, dismissed, sessionBound, forPr, prMode, prMode && stacked);
        }

        /** How many pending findings wait for the PR lane. */
        public int waitingForPr() {
            return forPr.size();
        }

        /** Whether there is anything to send. */
        public boolean pending() {
            return !toFix.isEmpty() || dismissed > 0;
        }

        /** The lane's counts: "2 to fix · 1 dismissed", or "Nothing to send"; then "· 3 wait for the PR". */
        public String countsText() {
            String lane;
            if (!pending()) {
                lane = "Nothing to send";
            } else {
                String fix = toFix.isEmpty() ? "" : toFix.size() + " to fix";
                String dismissedText = dismissed == 0 ? "" : dismissed + " dismissed";
                lane = fix.isEmpty() ? dismissedText : dismissedText.isEmpty() ? fix : fix + " · " + dismissedText;
            }
            int waiting = waitingForPr();
            return waiting == 0 ? lane
                    : lane + " · " + waiting + (waiting == 1 ? " waits" : " wait") + " for the PR";
        }
    }

    /** The session lane of a local review's {@code findings}. */
    public static Snapshot snapshot(List<ReviewAnnotation> findings, boolean sessionBound) {
        return snapshot(findings, sessionBound, false);
    }

    /**
     * The session lane of {@code findings} (one scope's), with
     * {@code sessionBound} as resolved for that scope; {@code prMode} when the
     * scope is a pull request review.
     */
    public static Snapshot snapshot(List<ReviewAnnotation> findings, boolean sessionBound, boolean prMode) {
        Objects.requireNonNull(findings, "findings");
        List<Item> toFix = findings.stream()
                .filter(finding -> ReviewTriageActions.forSession(finding, prMode))
                .filter(finding -> finding.triage() == Triage.CONFIRMED)
                .sorted(REVIEW_ORDER)
                .map(finding -> new Item(finding, commented(finding)))
                .toList();
        int dismissed = (int) findings.stream()
                .filter(finding -> ReviewTriageActions.forSession(finding, prMode))
                .filter(finding -> finding.triage() == Triage.DISMISSED)
                .count();
        List<Item> forPr = findings.stream()
                .filter(ReviewTriageActions::isPendingDecision)
                .filter(finding -> !ReviewTriageActions.forSession(finding, prMode))
                .sorted(REVIEW_ORDER)
                .map(finding -> new Item(finding, commented(finding)))
                .toList();
        return new Snapshot(toFix, dismissed, sessionBound, forPr, prMode, false);
    }

    /** Whether the reviewer wrote to the agent on this finding: a non-blank message of theirs in the thread. */
    private static boolean commented(ReviewAnnotation finding) {
        return finding.thread().stream()
                .anyMatch(message -> HUMAN.equals(message.author()) && !message.text().isBlank());
    }

    /** Review order: file path, then start line, then id. */
    static final Comparator<ReviewAnnotation> REVIEW_ORDER = Comparator.comparing(ReviewAnnotation::file)
            .thenComparingInt((ReviewAnnotation finding) -> line(finding.startKey()))
            .thenComparing(ReviewAnnotation::id);

    /** A line key's number for ordering; a malformed key sorts first. */
    private static int line(String key) {
        if (key == null || key.length() < 2) {
            return 0;
        }
        try {
            return Integer.parseInt(key.substring(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
