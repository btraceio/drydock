package app.drydock.intellij.tasks;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The backlog's single-threaded dispatcher. The IDE adapter serializes every
 * call on the EDT, with one exception: {@link Attempt#prepared} may arrive
 * off the EDT and only writes the attempt's {@code volatile} session field.
 */
final class BacklogDispatch<T, S> {
    private final Function<T, String> identity;
    private final Map<String, Attempt<T, S>> claimed = new HashMap<>();

    BacklogDispatch(Function<T, String> identity) {
        this.identity = identity;
    }

    static final class Run<T, S> {
        private final Deque<T> remaining;
        private final Set<Attempt<T, S>> occupied = new HashSet<>();
        private final int parallelism;
        private boolean canceled;
        private int skipped;
        private int failures;
        private int done;

        Run(List<T> issues, int parallelism) {
            this.remaining = new ArrayDeque<>(issues);
            this.parallelism = parallelism;
        }

        boolean finished() { return !canceled && remaining.isEmpty() && occupied.isEmpty(); }
        int skipped() { return skipped; }
        int failures() { return failures; }
        int done() { return done; }
        int queued() { return remaining.size(); }
    }

    static final class Attempt<T, S> {
        final T issue;
        final Run<T, S> run;
        private final String key;
        // The existing launch chain announces the id before spawn, off the EDT. A confirmed Done
        // may be delivered before the launch future; keep the slot until both callbacks settle.
        private volatile S session;
        private boolean launched;
        private boolean done;

        private Attempt(T issue, Run<T, S> run, String key) {
            this.issue = issue;
            this.run = run;
            this.key = key;
        }

        void prepared(S id) { session = id; }
    }

    boolean claimed(T issue) { return claimed.containsKey(identity.apply(issue)); }

    Attempt<T, S> next(Run<T, S> run, Predicate<T> alreadyInProgress) {
        if (run.canceled || run.occupied.size() >= run.parallelism) {
            return null;
        }
        while (!run.remaining.isEmpty()) {
            T issue = run.remaining.removeFirst();
            String key = identity.apply(issue);
            if (claimed.containsKey(key) || alreadyInProgress.test(issue)) {
                run.skipped++;
                continue;
            }
            Attempt<T, S> attempt = new Attempt<>(issue, run, key);
            claimed.put(key, attempt);
            run.occupied.add(attempt);
            return attempt;
        }
        return null;
    }

    void cancel(Run<T, S> run) {
        run.canceled = true;
        run.remaining.clear();
        // The catalog can identify successful launches from here. Pending launches keep their
        // claim across cancellation until the launch settles, even if another run starts first.
        run.occupied.removeIf(attempt -> attempt.launched && claimed.remove(attempt.key, attempt));
    }

    void launched(Attempt<T, S> attempt, S session) {
        if (!owns(attempt)) return;
        attempt.session = session;
        attempt.launched = true;
        if (attempt.done || attempt.run.canceled) release(attempt);
    }

    void launchFailed(Attempt<T, S> attempt) {
        if (!owns(attempt)) return;
        attempt.run.failures++;
        release(attempt);
    }

    Run<T, S> sessionDone(S session) {
        for (Attempt<T, S> attempt : claimed.values()) {
            if (session.equals(attempt.session) && !attempt.done) {
                attempt.done = true;
                attempt.run.done++;
                if (attempt.launched) release(attempt);
                return attempt.run;
            }
        }
        return null;
    }

    private boolean owns(Attempt<T, S> attempt) { return claimed.get(attempt.key) == attempt; }

    private void release(Attempt<T, S> attempt) {
        claimed.remove(attempt.key, attempt);
        attempt.run.occupied.remove(attempt);
    }
}
