package app.drydock.intellij.tasks;

import app.drydock.intellij.tasks.BacklogDispatch.Attempt;
import app.drydock.intellij.tasks.BacklogDispatch.Run;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BacklogDispatchTest {
    private final BacklogDispatch<String, String> dispatch = new BacklogDispatch<>(text -> text);
    private final Predicate<String> noKnownSession = ignored -> false;

    @Test
    void pendingAndRunningOccupySlotsAndDoneRefillsInOrder() {
        Run<String, String> run = new Run<>(List.of("a", "b", "c", "d", "e", "f"), 4);
        var a = expect(run, "a");
        var b = expect(run, "b");
        var c = expect(run, "c");
        var d = expect(run, "d");
        assertNull(dispatch.next(run, noKnownSession), "four pending launches exhaust the cap");
        dispatch.launched(b, "session-b");
        dispatch.launched(c, "session-c");
        dispatch.launched(d, "session-d");
        assertNull(dispatch.next(run, noKnownSession), "launch success does not free a slot");
        assertNull(dispatch.sessionDone("unrelated"));
        assertNull(dispatch.next(run, noKnownSession));
        assertEquals(run, dispatch.sessionDone("session-c"));
        var e = expect(run, "e");
        assertNull(dispatch.sessionDone("session-c"), "duplicate Done cannot consume another slot");
        assertNull(dispatch.next(run, noKnownSession));
        dispatch.launched(a, "session-a");
        dispatch.sessionDone("session-a");
        var f = expect(run, "f");
        assertFalse(run.finished(), "an empty queue still has active sessions");
        dispatch.launched(e, "session-e");
        dispatch.launched(f, "session-f");
        List.of("session-b", "session-d", "session-e", "session-f").forEach(dispatch::sessionDone);
        assertTrue(run.finished());
        assertEquals(6, run.done());
    }

    @Test
    void immediateDoneWaitsForTheLaunchFutureAndFailureSkipsWithoutRetry() {
        Run<String, String> run = new Run<>(List.of("a", "b", "c"), 1);
        var a = expect(run, "a");
        a.prepared("fast");
        assertEquals(run, dispatch.sessionDone("fast"));
        assertNull(dispatch.next(run, noKnownSession));
        dispatch.launched(a, "fast");
        var b = expect(run, "b");
        dispatch.launchFailed(b);
        expect(run, "c");
        assertEquals(1, run.done());
        assertEquals(1, run.failures());
    }

    @Test
    void cancellationCannotRefillAndRetainsTheCrossRunClaimUntilPendingLaunchSettles() {
        Run<String, String> first = new Run<>(List.of("overlap", "remaining"), 1);
        var held = expect(first, "overlap");
        held.prepared("old");
        dispatch.cancel(first);
        assertEquals(0, first.queued());
        assertNull(dispatch.next(first, noKnownSession));
        assertTrue(dispatch.claimed("overlap"));
        Run<String, String> second = new Run<>(List.of("overlap", "new"), 1);
        expect(second, "new");
        assertEquals(1, second.skipped());
        dispatch.launched(held, "old");
        assertFalse(dispatch.claimed("overlap"));
        assertNull(dispatch.sessionDone("old"));
        assertNull(dispatch.next(first, noKnownSession));
        assertNull(dispatch.next(second, noKnownSession));
    }

    @Test
    void refillRechecksKnownSessionsAndDoesNotDisturbOtherRuns() {
        Run<String, String> one = new Run<>(List.of("one", "known", "next"), 1);
        Run<String, String> two = new Run<>(List.of("two", "later"), 1);
        dispatch.launched(expect(one, "one"), "one-session");
        dispatch.launched(expect(two, "two"), "two-session");
        assertEquals(one, dispatch.sessionDone("one-session"));
        assertEquals("next", dispatch.next(one, "known"::equals).issue);
        assertEquals(1, one.skipped());
        assertNull(dispatch.next(two, noKnownSession));
    }

    private Attempt<String, String> expect(Run<String, String> run, String issue) {
        var next = dispatch.next(run, noKnownSession);
        assertEquals(issue, next == null ? null : next.issue);
        return next;
    }
}
