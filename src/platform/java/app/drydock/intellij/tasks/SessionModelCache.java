package app.drydock.intellij.tasks;

import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Bounded cache of each session's last transcript model, the row's model
 * token.
 *
 * <p>Reading a model is a blocking transcript tail read, and the tree gathers
 * on every input change, so the answer has to be remembered between gathers.
 * A stopped session's transcript does not change — its answer is reused while
 * the bound conversation id is. A running session's transcript does: an
 * in-session {@code /model} switch or a resume with a different model lands
 * there, so a running session is re-read every refresh; that is the "live
 * transcript read" the badge promises. Without a bound the memory would grow
 * with every session ever recorded; it is pruned to the current catalog on
 * every {@link #refresh}, like {@link ResumabilityCache}.</p>
 *
 * <p>A read that throws leaves the session absent so the next refresh
 * retries it rather than caching a guess.</p>
 */
final class SessionModelCache {

    private static final Logger LOG = System.getLogger(SessionModelCache.class.getName());

    /** What was read, and the answer: an answer is stale once the conversation id changes. */
    private record Known(Optional<String> agentSessionId, Optional<String> model) {
    }

    private final ConcurrentHashMap<ManagedSessionId, Known> known = new ConcurrentHashMap<>();

    /**
     * Brings the cache in line with the current catalog and returns the model
     * of every catalog session that named one.
     *
     * <p><strong>Blocking.</strong> The probe reads a transcript's tail; call
     * this off the EDT only, never from a paint or update path. Gathers
     * already run on a background executor.</p>
     *
     * @param catalog the current session catalog, running and stopped alike
     * @param running ids with a live agent process — those are re-read every
     *                refresh, because their transcript is the one still
     *                changing
     * @param probe   blocking read of a session's last transcript model;
     *                may throw {@link RuntimeException}, in which case the
     *                session is left absent (retried next time)
     * @return an immutable map from each catalog id to the model its
     *         transcript last named; sessions with no conversation, no
     *         transcript model, or a failed read are absent from it
     */
    Map<ManagedSessionId, Optional<String>> refresh(List<ManagedAgentSession> catalog,
                                                    Set<ManagedSessionId> running,
                                                    Function<ManagedAgentSession, Optional<String>> probe) {
        Set<ManagedSessionId> live = new HashSet<>(running);
        Set<ManagedSessionId> catalogIds = catalog.stream()
                .map(ManagedAgentSession::id).collect(Collectors.toSet());
        known.keySet().retainAll(catalogIds);

        Map<ManagedSessionId, Optional<String>> fresh = new HashMap<>();
        for (ManagedAgentSession session : catalog) {
            ManagedSessionId id = session.id();
            if (session.agentSessionId().isEmpty()) {
                known.remove(id);
                continue;
            }
            Known prior = known.get(id);
            if (prior != null && !live.contains(id)
                    && prior.agentSessionId().equals(session.agentSessionId())) {
                fresh.put(id, prior.model());
                continue;
            }
            try {
                Optional<String> model = probe.apply(session);
                known.put(id, new Known(session.agentSessionId(), model));
                fresh.put(id, model);
            } catch (RuntimeException e) {
                // A read failure answers nothing: leave the session absent so
                // the next refresh retries it instead of caching a guess.
                known.remove(id);
                LOG.log(Level.DEBUG, "Model read failed for " + id + "; will retry", e);
            }
        }
        return Map.copyOf(fresh);
    }

    /** Empties the cache; the next refresh re-reads everything. */
    void clear() {
        known.clear();
    }

    /** Current entry count, for tests; never more than the catalog. */
    int size() {
        return known.size();
    }
}
