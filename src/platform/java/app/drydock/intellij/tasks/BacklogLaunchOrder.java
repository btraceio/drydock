package app.drydock.intellij.tasks;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;

/** A batch submits on the EDT. Preparation may finish in any order, but launch handoff is FIFO. */
final class BacklogLaunchOrder {
    private final Executor handoffExecutor;
    private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);

    BacklogLaunchOrder(Executor handoffExecutor) {
        this.handoffExecutor = handoffExecutor;
    }

    <T, R> CompletableFuture<R> submit(CompletableFuture<T> prepared,
                                        Function<T, CompletableFuture<R>> launch) {
        var handoff = tail.thenCompose(ignored -> prepared).thenApplyAsync(launch, handoffExecutor);
        // Advance once the launcher has accepted the work, not when the session starts.
        // Failed preparation or a synchronous refusal must also let the next issue through.
        tail = handoff.handle((ignored, failure) -> null);
        return handoff.thenCompose(Function.identity());
    }
}
