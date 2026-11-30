package app.drydock.intellij.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionDoneNotificationTest {
    @Test
    void aTimedOutWaitStillNotifiesWhenTheSessionIsRemoved() {
        var removal = new CompletableFuture<Void>();
        var notifications = new AtomicInteger();
        var done = SessionDone.notifyOnRemoval(removal, notifications::incrementAndGet);
        assertThrows(TimeoutException.class, () -> done.get(0, TimeUnit.SECONDS));
        assertFalse(removal.isDone());
        assertEquals(0, notifications.get());

        removal.complete(null);
        done.join();
        assertEquals(1, notifications.get());
    }

    @Test
    void aFailedRemovalDoesNotNotifyTheBacklog() {
        var removal = new CompletableFuture<Void>();
        var notifications = new AtomicInteger();
        var done = SessionDone.notifyOnRemoval(removal, notifications::incrementAndGet);
        var failure = new IllegalStateException("removal refused");
        removal.completeExceptionally(failure);
        assertSame(failure, assertThrows(CompletionException.class, done::join).getCause());
        assertEquals(0, notifications.get());
    }

    @Test
    void aRemovalThatFinishesInTimeIsReportedRemoved() {
        var outcome = new Recorded();
        SessionDone.awaitRemoval(CompletableFuture.completedFuture(null), 1, TimeUnit.SECONDS, outcome);
        assertEquals(List.of("removed"), outcome.events);
    }

    @Test
    void aRemovalThatFailsInTimeIsReportedFailedWithItsCause() {
        var outcome = new Recorded();
        var failure = new IllegalStateException("removal refused");
        SessionDone.awaitRemoval(CompletableFuture.failedFuture(failure), 1, TimeUnit.SECONDS, outcome);
        assertEquals(List.of("failed"), outcome.events);
        assertSame(failure, outcome.cause);
    }

    @Test
    void aTimedOutWaitIsProvisionalAndALateSuccessIsStillReportedRemoved() {
        var removal = new CompletableFuture<Void>();
        var outcome = new Recorded();
        SessionDone.awaitRemoval(removal, 0, TimeUnit.SECONDS, outcome);
        assertEquals(List.of("stillRunning"), outcome.events);
        assertFalse(removal.isDone(), "the wait must not cancel the removal");

        removal.complete(null);
        assertEquals(List.of("stillRunning", "removed-late"), outcome.events);
    }

    @Test
    void aTimedOutWaitFollowedByALateFailureIsReportedFailedNotRemoved() {
        var removal = new CompletableFuture<Void>();
        var outcome = new Recorded();
        SessionDone.awaitRemoval(removal, 0, TimeUnit.SECONDS, outcome);
        var failure = new IllegalStateException("removal refused");
        removal.completeExceptionally(failure);
        assertEquals(List.of("stillRunning", "failed-late"), outcome.events);
        assertSame(failure, outcome.cause);
    }

    @Test
    void anInterruptedWaitKeepsTheFlagAndStillReportsTheRealOutcome() {
        var removal = new CompletableFuture<Void>();
        var outcome = new Recorded();
        Thread.currentThread().interrupt();
        try {
            SessionDone.awaitRemoval(removal, 1, TimeUnit.SECONDS, outcome);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        removal.complete(null);
        assertEquals(List.of("stillRunning", "removed-late"), outcome.events);
    }

    private static final class Recorded implements SessionDone.RemovalOutcome {
        final List<String> events = new ArrayList<>();
        Throwable cause;

        @Override
        public void removed(boolean late) {
            events.add(late ? "removed-late" : "removed");
        }

        @Override
        public void failed(Throwable failure, boolean late) {
            cause = failure;
            events.add(late ? "failed-late" : "failed");
        }

        @Override
        public void stillRunning() {
            events.add("stillRunning");
        }
    }
}
