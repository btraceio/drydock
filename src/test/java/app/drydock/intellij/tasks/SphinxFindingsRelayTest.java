package app.drydock.intellij.tasks;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import app.drydock.domain.SessionActivity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SphinxFindingsRelayTest {

    @Test
    void theFollowUpGoesOutOnlyWhenATurnThatWorkedEnds() {
        // Before the first BUSY, an idle or silent session is still starting: nothing is sent.
        assertEquals(SphinxFindingsRelay.Step.WAIT, SphinxFindingsRelay.step(false, Optional.of(SessionActivity.IDLE)));
        assertEquals(SphinxFindingsRelay.Step.WAIT, SphinxFindingsRelay.step(false, Optional.empty()));
        assertEquals(SphinxFindingsRelay.Step.SEEN_BUSY, SphinxFindingsRelay.step(false, Optional.of(SessionActivity.BUSY)));

        assertEquals(SphinxFindingsRelay.Step.WAIT, SphinxFindingsRelay.step(true, Optional.of(SessionActivity.BUSY)));
        assertEquals(SphinxFindingsRelay.Step.SEND, SphinxFindingsRelay.step(true, Optional.of(SessionActivity.IDLE)));
        assertEquals(SphinxFindingsRelay.Step.SEND,
                SphinxFindingsRelay.step(true, Optional.of(SessionActivity.IDLE_ATTENTION)));
        assertEquals(SphinxFindingsRelay.Step.WAIT,
                SphinxFindingsRelay.step(true, Optional.of(SessionActivity.NEEDS_ATTENTION)),
                "a permission prompt is not the end of the turn");
        assertEquals(SphinxFindingsRelay.Step.DISARM, SphinxFindingsRelay.step(true, Optional.empty()));
        assertEquals(SphinxFindingsRelay.Step.DISARM,
                SphinxFindingsRelay.step(true, Optional.of(SessionActivity.UNKNOWN)));
    }

    @Test
    void theFollowUpIsOneLineNamingTheScopeTheToolAndTheSource() {
        String prompt = SphinxFindingsRelay.followUp("rs_ABC");
        assertFalse(prompt.contains("\n") || prompt.contains("\r"), "the terminal submits at a line break");
        assertTrue(prompt.contains("scopeId rs_ABC"), prompt);
        assertTrue(prompt.contains("review_finding"), prompt);
        assertTrue(prompt.contains("source \"sphinx\""), prompt);
        assertTrue(prompt.contains("blocking, deviation, question or nit"), prompt);
    }

    @Test
    void theScopeWaitAnswersTheResolvedScope() {
        assertEquals(Optional.of("rs_1"), SphinxFindingsRelay.awaitScope("s",
                () -> Optional.of(CompletableFuture.completedFuture("rs_1")), 1, TimeUnit.SECONDS));
    }

    @Test
    void theScopeWaitAnswersEmptyForEveryFailureAndNeverThrows() {
        assertEquals(Optional.empty(), SphinxFindingsRelay.<String>awaitScope("s", Optional::empty, 1,
                TimeUnit.SECONDS), "the review service is not ready");
        assertEquals(Optional.empty(), SphinxFindingsRelay.<String>awaitScope("s", () -> {
            throw new IllegalStateException("the plugin service is gone");
        }, 1, TimeUnit.SECONDS), "the lookup itself throws, as at shutdown");
        assertEquals(Optional.empty(), SphinxFindingsRelay.awaitScope("s",
                () -> Optional.of(CompletableFuture.<String>failedFuture(new IllegalStateException("not a worktree"))),
                1, TimeUnit.SECONDS), "the resolution fails");
        assertEquals(Optional.empty(), SphinxFindingsRelay.awaitScope("s",
                () -> Optional.of(new CompletableFuture<String>()), 10, TimeUnit.MILLISECONDS),
                "the resolution outlasts the wait");
    }

    @Test
    void anInterruptedScopeWaitAnswersEmptyAndKeepsTheInterrupt() {
        Thread.currentThread().interrupt();
        try {
            assertEquals(Optional.empty(), SphinxFindingsRelay.awaitScope("s",
                    () -> Optional.of(new CompletableFuture<String>()), 1, TimeUnit.SECONDS));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
