package app.drydock.intellij.tasks;

import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Coalesces task-tree refreshes while retaining deferred worktree invalidation. */
final class TaskTreeRefreshRequests {

    /**
     * @param oldestRequestNanos when the oldest request this pass serves was
     *        made ({@link System#nanoTime}); {@code 0} when nothing was
     *        recorded, so the pass log can skip the reaction measure
     */
    record Pass(long version, boolean worktreesChanged, long oldestRequestNanos) { }

    private final AtomicBoolean pending = new AtomicBoolean();
    private final AtomicBoolean worktreesChanged = new AtomicBoolean();
    private final AtomicLong version = new AtomicLong();
    /**
     * Guards the version bump with its timestamp, and a pass's version read
     * with the consumption of the stamps it serves: without it a request
     * could bump the version, a pass could begin and consume up to it, and
     * only then the stamp land — surviving the pass that served it and
     * skewing the next pass's reaction/queue measure. Both sections are tiny
     * and run once per request or pass.
     */
    private final Object lock = new Object();
    /** When each unserved version was requested; the pass log reads the oldest to measure reaction latency. */
    private final TreeMap<Long, Long> requestedAt = new TreeMap<>();

    void request(boolean changedWorktrees) {
        synchronized (lock) {
            if (changedWorktrees) {
                worktreesChanged.set(true);
            }
            requestedAt.put(version.incrementAndGet(), System.nanoTime());
        }
    }

    Optional<Pass> beginPass() {
        if (!pending.compareAndSet(false, true)) {
            return Optional.empty();
        }
        synchronized (lock) {
            long v = version.get();
            return Optional.of(new Pass(v, worktreesChanged.getAndSet(false), consumeRequestsUpTo(v)));
        }
    }

    /**
     * The earliest request time among the unserved versions up to {@code v}
     * — what a user has already been waiting at the moment this pass starts
     * — and drops the served entries so the map cannot grow unbounded.
     * Called under {@link #lock}.
     */
    private long consumeRequestsUpTo(long v) {
        Long oldest = null;
        for (long stamp : requestedAt.headMap(v, true).values()) {
            if (oldest == null || stamp < oldest) {
                oldest = stamp;
            }
        }
        requestedAt.headMap(v, true).clear();
        return oldest == null ? 0L : oldest;
    }

    long version() {
        return version.get();
    }

    void finishPass() {
        pending.set(false);
    }
}
