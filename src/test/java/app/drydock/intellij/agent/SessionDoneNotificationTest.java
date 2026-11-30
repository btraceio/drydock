package app.drydock.intellij.agent;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}
