package app.drydock.intellij.tasks;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BacklogLaunchOrderTest {
    @Test
    void readyOutOfOrderStillHandsOffInOrderWithoutWaitingForSessionStartup() {
        var edt = new ArrayDeque<Runnable>();
        var order = new BacklogLaunchOrder(edt::add);
        var handedOff = new ArrayList<String>();
        var first = new CompletableFuture<String>();
        var second = new CompletableFuture<String>();
        var firstStarted = new CompletableFuture<String>();
        var one = order.submit(first, issue -> {
            handedOff.add(issue);
            return firstStarted;
        });
        var two = order.submit(second, issue -> {
            handedOff.add(issue);
            return CompletableFuture.completedFuture(issue);
        });

        second.complete("second");
        assertTrue(edt.isEmpty());
        first.complete("first");
        assertEquals(1, edt.size());
        edt.remove().run();
        assertEquals(List.of("first"), handedOff);
        edt.remove().run();
        assertEquals(List.of("first", "second"), handedOff);
        assertFalse(one.isDone());
        assertEquals("second", two.join());
        firstStarted.complete("first started");
        assertEquals("first started", one.join());
    }

    @Test
    void failedPreparationAndThrownHandoffDoNotBlockLaterIssues() {
        var order = new BacklogLaunchOrder(Runnable::run);
        var failed = new CompletableFuture<String>();
        var failure = new IllegalStateException("preparation failed");
        var one = order.submit(failed, CompletableFuture::completedFuture);
        var two = order.submit(CompletableFuture.completedFuture("refused"), issue -> {
            throw new IllegalStateException(issue);
        });
        var three = order.submit(CompletableFuture.completedFuture("next"), CompletableFuture::completedFuture);
        assertFalse(three.isDone());
        failed.completeExceptionally(failure);
        assertSame(failure, one.handle((unused, error) -> error.getCause()).join());
        assertEquals("refused", two.handle((unused, error) -> error.getCause().getMessage()).join());
        assertEquals("next", three.join());
    }
}
