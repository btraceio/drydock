package app.drydock.editorqa;

import app.drydock.agent.api.AgentKind;
import app.drydock.app.ApplicationStateStore;
import app.drydock.app.ApplicationStateStore.DuplicateMarkedSessionException;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedAgentSession.SessionPurpose;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.SessionMode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * The catalog half of the editor Q&amp;A coordinator: the marked READ_ONLY row
 * of a checkout and the provider conversation ID saved on it, plus the
 * transport half — a transport-launched ask mints no catalog row, so its
 * binding (owner, harness, proven conversation) lives in the checkout's
 * durable history partition and this class holds the in-memory row mirror.
 * Every change goes through {@link ApplicationStateStore#update} (the single
 * writer) or the history partition's own one-writer discipline; no
 * load-then-save. The row, the proven conversation and the launch are
 * separate things here: this class only knows the first two.
 *
 * <p>Reservation order is the contract's: insert/return the marked row by
 * one compare-and-insert (catalog asks), or resolve the partition binding
 * (transport asks), then require a <em>durable</em> flush before the caller
 * may commit the first history record. A row or binding that is already
 * durable in this process is not flushed again.
 *
 * <p>Adoption: a checkout can move between the transport and the session
 * pipeline between turns, and the two mint different owner identities.
 * Reservation adopts a history owned by another identity when every record
 * is settled (ownership is rewritten, the conversation context starts
 * fresh); an unsettled record refuses visibly — the in-flight turn belongs
 * to its owner.</p>
 */
public final class EditorAskRowBinder {

    /** A visible recovery problem (duplicate row, inconsistent owner, unsaved catalog). */
    public static final class RowException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public RowException(String message) {
            super(message);
        }
    }

    private final ApplicationStateStore catalog;
    private final EditorAskHistoryStore history;
    private final Set<ManagedSessionId> durable = ConcurrentHashMap.newKeySet();
    private final Map<ManagedSessionId, ManagedAgentSession> ephemeral = new ConcurrentHashMap<>();

    /** A catalog-only binder: pipeline asks work, transport asks are refused (tests). */
    public EditorAskRowBinder(ApplicationStateStore catalog) {
        this(catalog, null);
    }

    public EditorAskRowBinder(ApplicationStateStore catalog, EditorAskHistoryStore history) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.history = history;
    }

    /** The stable owner identity of a transport-launched ask for {@code canonicalRoot}. */
    public static ManagedSessionId ephemeralId(String canonicalRoot) {
        return EditorAskRowBinding.ephemeralOwner(canonicalRoot);
    }

    /**
     * Returns the checkout's row for {@code candidate}: a catalog ask
     * inserts/returns the marked row and proves it is on disk; a transport
     * ask resolves the partition binding and returns the in-memory mirror.
     * A history owned by another identity is adopted when every record is
     * settled, and refused otherwise. Blocking: background thread only. A
     * crash after a row-only reservation leaves a row the next call reuses.
     */
    public ManagedAgentSession reserve(ManagedAgentSession candidate, boolean catalogRow) {
        if (candidate.purpose() != SessionPurpose.EDITOR_QA || candidate.binding().mode() != SessionMode.READ_ONLY) {
            throw new RowException("The Q&A session row must be marked and read-only.");
        }
        return catalogRow ? reserveCatalog(candidate) : reserveEphemeral(candidate);
    }

    private ManagedAgentSession reserveCatalog(ManagedAgentSession candidate) {
        ManagedAgentSession row;
        try {
            row = catalog.ensureMarkedSession(candidate);
        } catch (DuplicateMarkedSessionException e) {
            throw new RowException("This checkout has more than one Q&A session in the catalog; "
                    + "remove the extra rows to continue.");
        }
        adoptIfForeign(row.id(), row.workingDirectory().toString());
        if (!durable.contains(row.id())) {
            if (!catalog.flushDurably()) {
                throw new RowException("The session catalog could not be saved; the question was not sent.");
            }
            durable.add(row.id());
        }
        return row;
    }

    private ManagedAgentSession reserveEphemeral(ManagedAgentSession candidate) {
        if (history == null) {
            throw new RowException("The editor Q&A transport needs the history store; it is not wired.");
        }
        String root = candidate.workingDirectory().toString();
        // A pipeline-created partition carries records but no binding; a
        // transport-created one carries both. Either way, a history owned by
        // another identity is adopted (or refused while a turn is in flight)
        // before this ask binds to it.
        adoptIfForeign(candidate.id(), root);
        Optional<EditorAskRowBinding> existing = history.binding(root);
        boolean fresh = existing.isEmpty() && history.records(root).isEmpty();
        EditorAskRowBinding binding = existing.orElseGet(() -> new EditorAskRowBinding(candidate.id(), null, null));
        ManagedAgentSession row = binding.harness().isPresent()
                && binding.harness().get() != candidate.binding().kind()
                // The durable harness wins: its proven conversation (if any)
                // was started under it, and the candidate's kind is only this
                // process's default.
                ? candidate.withAgentKind(binding.harness().get())
                : candidate;
        ManagedAgentSession mirror = row.withAgentSessionId(binding.provenConversation());
        ephemeral.put(row.id(), mirror);
        if (fresh) {
            history.saveBinding(root, binding).join();
        }
        return mirror;
    }

    /**
     * When {@code root}'s history is owned by another identity — by its
     * durable binding or, in its absence, by its records — adopt it for
     * {@code row}: settled history rebinds (records' owners rewritten, the
     * conversation context starts fresh); an unsettled record refuses —
     * the in-flight turn belongs to its owner. A null history store (a
     * catalog-only binder) skips adoption, as before this rule existed.
     */
    private void adoptIfForeign(ManagedSessionId row, String root) {
        if (history == null) {
            return;
        }
        EditorAskRowBinding binding = history.binding(root).orElse(null);
        if (binding != null && binding.owner().equals(row)) {
            return;
        }
        if (binding == null) {
            List<EditorAskRecord> records = history.records(root);
            if (records.isEmpty() || records.getFirst().owner().equals(row)) {
                return;
            }
        }
        try {
            history.adopt(root, row).join();
        } catch (RuntimeException e) {
            // The store's own message (unsettled turn, unusable partition) is
            // the recovery text the admission reports.
            Throwable cause = e instanceof CompletionException cc && cc.getCause() != null
                    ? cc.getCause() : e;
            throw new RowException(cause.getMessage() == null ? cause.toString() : cause.getMessage());
        }
    }

    /** A partition whose records name another owner row is a recovery error, never a guessed binding. */
    public void checkOwner(ManagedSessionId row, List<EditorAskRecord> records) {
        for (EditorAskRecord record : records) {
            if (!record.owner().equals(row)) {
                throw new RowException("This checkout's Q&A history belongs to a different session row; "
                        + "it is not reused automatically.");
            }
        }
    }

    /** The live entry of {@code row}: the catalog row, or a transport row's in-memory mirror. */
    public Optional<ManagedAgentSession> current(ManagedSessionId row) {
        ManagedAgentSession mirror = ephemeral.get(row);
        if (mirror != null) {
            return Optional.of(mirror);
        }
        return catalog.state().sessions().stream().filter(s -> s.id().equals(row)).findFirst();
    }

    /** The marked row for a canonical checkout directory, if any (restart recovery). */
    public Optional<ManagedAgentSession> markedFor(Path canonicalRoot) {
        return catalog.markedSession(canonicalRoot);
    }

    /** Whether {@code row} is a transport-launched ask's in-memory mirror, not a catalog row. */
    public boolean isEphemeral(ManagedSessionId row) {
        return ephemeral.containsKey(row);
    }

    /**
     * Saves {@code conversationId} as the row's proven conversation of
     * {@code kind}. The caller has already validated provider, root and
     * launch generation; this only rejects an unbounded or control-laden ID.
     * A transport row persists it in the checkout's history partition.
     */
    public boolean saveConversation(ManagedSessionId row, AgentKind kind, String conversationId) {
        if (conversationId == null || conversationId.isBlank() || conversationId.length() > 256
                || conversationId.chars().anyMatch(Character::isISOControl)) {
            return false;
        }
        return edit(row, s -> {
            ManagedAgentSession withKind = s.binding().kind() == kind ? s : s.withAgentKind(kind);
            return withKind.withAgentSessionId(Optional.of(conversationId));
        }, kind, conversationId);
    }

    /** Clears the stale conversation ID (context lost); the row and its history stay. */
    public boolean clearConversation(ManagedSessionId row) {
        return edit(row, s -> s.withAgentSessionId(Optional.empty()), null, null);
    }

    /** A fresh conversation under {@code kind}: the row keeps its identity, only the harness changes. */
    public boolean useHarness(ManagedSessionId row, AgentKind kind) {
        return edit(row, s -> s.binding().kind() == kind ? s : s.withAgentKind(kind).withAgentSessionId(Optional.empty()),
                kind, null);
    }

    /**
     * Why an ordinary Forget must not remove this row, or empty when it may
     * go. A marked row that retains history (or has unfinished work) stays:
     * its history is associated with this session ID.
     */
    public static Optional<String> forgetProtection(ManagedAgentSession session, boolean retainsHistory) {
        if (session.purpose() == SessionPurpose.EDITOR_QA && retainsHistory) {
            return Optional.of("This is the checkout's Q&A session and it still holds answered questions. "
                    + "Forgetting it would strand their links.");
        }
        return Optional.empty();
    }

    /**
     * Applies {@code change} to the row: the catalog row through the single
     * writer, a transport row's in-memory mirror plus the partition binding
     * (the mirror's durable half — the next process resumes from it).
     * {@code provenKind} is the harness whose conversation the change
     * concerns; {@code provenConversation} null with a non-null kind means a
     * fresh conversation under that harness, both null means a plain clear.
     */
    private boolean edit(ManagedSessionId row, UnaryOperator<ManagedAgentSession> change,
                         AgentKind provenKind, String provenConversation) {
        ManagedAgentSession mirror = ephemeral.get(row);
        if (mirror != null) {
            ManagedAgentSession updated = change.apply(mirror);
            ephemeral.put(row, updated);
            if (history != null) {
                history.saveBinding(mirror.workingDirectory().toString(),
                        new EditorAskRowBinding(row, updated.binding().kind(), provenConversation)).join();
            }
            return true;
        }
        boolean[] found = {false};
        catalog.update(state -> {
            List<ManagedAgentSession> sessions = new ArrayList<>(state.sessions());
            for (int i = 0; i < sessions.size(); i++) {
                ManagedAgentSession s = sessions.get(i);
                if (s.id().equals(row) && s.purpose() == SessionPurpose.EDITOR_QA) {
                    sessions.set(i, change.apply(s));
                    found[0] = true;
                }
            }
            return found[0] ? state.withSessions(List.copyOf(sessions)) : state;
        });
        return found[0];
    }
}
