package app.drydock.intellij.tasks;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskTreeRefreshRequestsTest {

    @Test
    void worktreeChangeDuringAScanInvalidatesTheFollowUpScan() {
        TaskTreeRefreshRequests requests = new TaskTreeRefreshRequests();

        requests.request(false);
        TaskTreeRefreshRequests.Pass first = requests.beginPass().orElseThrow();
        assertEquals(1, first.version());
        assertFalse(first.worktreesChanged());

        requests.request(true);
        assertEquals(Optional.empty(), requests.beginPass(), "the current scan still owns the refresh");
        requests.finishPass();

        TaskTreeRefreshRequests.Pass second = requests.beginPass().orElseThrow();
        assertEquals(2, second.version());
        assertTrue(second.worktreesChanged(),
                "the removal's invalidation must survive until the earlier scan has finished");
    }

    @Test
    void aPassReportsTheOldestRequestItServesAndConsumesItsStamps() throws Exception {
        TaskTreeRefreshRequests requests = new TaskTreeRefreshRequests();

        long beforeFirst = System.nanoTime();
        requests.request(false);
        long afterFirst = System.nanoTime();
        TaskTreeRefreshRequests.Pass first = requests.beginPass().orElseThrow();
        assertNotEquals(0L, first.oldestRequestNanos(), "a served request is recorded");
        assertTrue(first.oldestRequestNanos() - beforeFirst >= 0 && afterFirst - first.oldestRequestNanos() >= 0,
                "the stamp is the request's own time");

        // Two requests coalesced behind the running pass: the next pass
        // reports the earlier one — what the user has waited longest for.
        long beforeSecond = System.nanoTime();
        requests.request(false);
        long afterSecond = System.nanoTime();
        Thread.sleep(2);
        requests.request(false);
        requests.finishPass();
        TaskTreeRefreshRequests.Pass second = requests.beginPass().orElseThrow();
        assertEquals(3, second.version());
        assertTrue(second.oldestRequestNanos() - beforeSecond >= 0
                        && afterSecond - second.oldestRequestNanos() >= 0,
                "the coalesced pass reports the earliest of its requests, never a later one"
                        + " nor the stamp the first pass already served");

        // Every stamp up to the served version was consumed: a pass with
        // nothing new to serve has nothing recorded.
        requests.finishPass();
        TaskTreeRefreshRequests.Pass idle = requests.beginPass().orElseThrow();
        assertEquals(3, idle.version());
        assertEquals(0L, idle.oldestRequestNanos(), "a pass serving no new request records no reaction");

        // And the measure advances: the next request's pass reports its own
        // stamp, not one a served version left behind.
        requests.finishPass();
        long beforeThird = System.nanoTime();
        requests.request(false);
        TaskTreeRefreshRequests.Pass third = requests.beginPass().orElseThrow();
        assertTrue(third.oldestRequestNanos() - beforeThird >= 0,
                "a served version's stamp never survives into a later pass");
    }
}
