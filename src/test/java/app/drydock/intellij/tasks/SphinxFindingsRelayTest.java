package app.drydock.intellij.tasks;

import java.util.Optional;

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
}
