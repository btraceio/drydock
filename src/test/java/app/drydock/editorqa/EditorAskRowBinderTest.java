package app.drydock.editorqa;

import app.drydock.agent.api.AgentKind;
import app.drydock.app.ApplicationStateStore;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedAgentSession.SessionPurpose;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PrLink;
import app.drydock.domain.PrState;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SessionWorkspace;
import app.drydock.editorqa.EditorAskHistoryStore;
import app.drydock.editorqa.EditorAskRowBinder.RowException;
import app.drydock.state.ApplicationStateRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EditorAskRowBinderTest {

    private static final Path ROOT = Path.of("/tmp/qa-binder-repo").toAbsolutePath();

    private static final class Repo implements ApplicationStateRepository {
        volatile ApplicationState state = ApplicationState.empty();
        final AtomicBoolean failSave = new AtomicBoolean();

        @Override
        public ApplicationState load() {
            return state;
        }

        @Override
        public void save(ApplicationState s) {
            if (failSave.get()) {
                throw new IllegalStateException("disk full");
            }
            state = s;
        }
    }

    private final Repo repo = new Repo();
    private final ApplicationStateStore catalog = ApplicationStateStore.forRepository(repo);
    private final EditorAskRowBinder binder = new EditorAskRowBinder(catalog);

    @Test
    void reserveInsertsOnceAndReturnsTheSameRow() {
        ManagedAgentSession first = binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true);
        ManagedAgentSession second = binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true);
        assertEquals(first.id(), second.id());
        assertEquals(1, catalog.state().sessions().size());
        assertEquals(SessionMode.READ_ONLY, first.binding().mode());
    }

    @Test
    void unmarkedOrWritableCandidateIsRefused() {
        ManagedAgentSession ordinary = EditorAskCoordinatorTest.candidate(ROOT)
                .toBuilder().purpose(SessionPurpose.ORDINARY).build();
        assertThrows(RowException.class, () -> binder.reserve(ordinary, true));
        ManagedAgentSession writable = EditorAskCoordinatorTest.candidate(ROOT).withMode(SessionMode.WRITES);
        assertThrows(RowException.class, () -> binder.reserve(writable, true));
    }

    @Test
    void unsavedCatalogIsAVisibleErrorAndIsRetriedNextTime() {
        repo.failSave.set(true);
        assertThrows(RowException.class, () -> binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true));
        repo.failSave.set(false);
        ManagedAgentSession row = binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true);
        assertTrue(repo.state.sessions().stream().anyMatch(s -> s.id().equals(row.id())));
    }

    @Test
    void duplicateMarkedRowsAreARecoveryErrorNotAGuess() {
        catalog.update(s -> s.withSessions(List.of(EditorAskCoordinatorTest.candidate(ROOT),
                EditorAskCoordinatorTest.candidate(ROOT))));
        assertThrows(RowException.class, () -> binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true));
    }

    @Test
    void foreignOwnerInHistoryIsRefused() {
        ManagedAgentSession row = binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true);
        EditorAskRecord foreign = new EditorAskRecord(EditorAskRecord.newId(), 0, ManagedSessionId.newId(), "a.txt",
                new EditorAskRecord.TextRange(0, 1, 0, 0, 0, 1), "x", "q", Instant.EPOCH,
                EditorAskRecord.Status.ANSWERED, null, "a", Instant.EPOCH, null);
        assertThrows(RowException.class, () -> binder.checkOwner(row.id(), List.of(foreign)));
        binder.checkOwner(row.id(), List.of());
    }

    @Test
    void conversationIsSavedClearedAndValidated() {
        ManagedAgentSession row = binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true);
        assertFalse(binder.saveConversation(row.id(), AgentKind.CLAUDE, "  "));
        assertFalse(binder.saveConversation(row.id(), AgentKind.CLAUDE, "bad\nid"));
        assertTrue(binder.saveConversation(row.id(), AgentKind.PI, "pi-1"));
        ManagedAgentSession saved = binder.current(row.id()).orElseThrow();
        assertEquals(AgentKind.PI, saved.binding().kind());
        assertEquals(Optional.of("pi-1"), saved.binding().sessionId());
        assertTrue(binder.clearConversation(row.id()));
        assertEquals(Optional.empty(), binder.current(row.id()).orElseThrow().binding().sessionId());
        assertFalse(binder.clearConversation(ManagedSessionId.newId()));
    }

    @Test
    void forgetProtectionNeedsAMarkedRowWithHistory() {
        ManagedAgentSession marked = EditorAskCoordinatorTest.candidate(ROOT);
        assertTrue(EditorAskRowBinder.forgetProtection(marked, true).isPresent());
        assertTrue(EditorAskRowBinder.forgetProtection(marked, false).isEmpty());
        ManagedAgentSession ordinary = marked.toBuilder().purpose(SessionPurpose.ORDINARY).build();
        assertTrue(EditorAskRowBinder.forgetProtection(ordinary, true).isEmpty());
    }

    // ---- transport (ephemeral) rows ----

    @TempDir
    Path temp;

    private EditorAskHistoryStore history() {
        return new EditorAskHistoryStore(temp.resolve("base"));
    }

    static ManagedAgentSession ephemeralCandidate(Path root) {
        Instant now = Instant.EPOCH;
        return new ManagedAgentSession.Builder(
                EditorAskRowBinder.ephemeralId(root.toString()), RepositoryId.newId(),
                "Drydock Q&A — repo",
                new AgentBinding(AgentKind.PI, Optional.empty(), Optional.empty(), SessionMode.READ_ONLY),
                new SessionWorkspace(root, Optional.empty(), true), now)
                .purpose(SessionPurpose.EDITOR_QA).build();
    }

    @Test
    void transportAskMintsNoCatalogRowAndResumesAcrossBinders() {
        try (EditorAskHistoryStore history = history()) {
            EditorAskRowBinder binder = new EditorAskRowBinder(catalog, history);
            ManagedAgentSession mirror = binder.reserve(ephemeralCandidate(ROOT), false);
            assertEquals(EditorAskRowBinder.ephemeralId(ROOT.toString()), mirror.id());
            assertEquals(0, catalog.state().sessions().size(), "a transport ask mints no catalog row");
            assertTrue(binder.current(mirror.id()).isPresent());
            assertTrue(binder.saveConversation(mirror.id(), AgentKind.PI, "pi-1"));
            // A later process (fresh binder, same store, fresh candidate) resumes the binding.
            EditorAskRowBinder later = new EditorAskRowBinder(catalog, history);
            ManagedAgentSession resumed = later.reserve(ephemeralCandidate(ROOT), false);
            assertEquals(mirror.id(), resumed.id());
            assertEquals(Optional.of("pi-1"), resumed.binding().sessionId());
            assertEquals(AgentKind.PI, resumed.binding().kind());
            assertEquals(0, catalog.state().sessions().size());
        }
    }

    @Test
    void transportAskAdoptsPipelineHistoryAndBack() throws Exception {
        try (EditorAskHistoryStore history = history()) {
            EditorAskRowBinder binder = new EditorAskRowBinder(catalog, history);
            ManagedAgentSession row = binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true);
            history.admit(ROOT.toString(), new EditorAskRecord(EditorAskRecord.newId(), 0, row.id(), "a.txt",
                    new EditorAskRecord.TextRange(0, 1, 0, 0, 0, 1), "x", "q", Instant.EPOCH,
                    EditorAskRecord.Status.ANSWERED, null, "a", Instant.EPOCH, null)).join();
            // Transport takes over the settled history: ownership is rewritten.
            ManagedAgentSession mirror = binder.reserve(ephemeralCandidate(ROOT), false);
            assertEquals(mirror.id(), history.records(ROOT.toString()).getFirst().owner());
            assertEquals(Optional.of(mirror.id()), history.binding(ROOT.toString()).map(EditorAskRowBinding::owner));
            // And back: the pipeline row adopts the transport-owned history.
            ManagedAgentSession again = binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true);
            assertEquals(row.id(), history.records(ROOT.toString()).getFirst().owner());
            assertEquals(Optional.of(row.id()), history.binding(ROOT.toString()).map(EditorAskRowBinding::owner));
            assertEquals(again.id(), row.id());
        }
    }

    @Test
    void unsettledHistoryRefusesAdoption() throws Exception {
        try (EditorAskHistoryStore history = history()) {
            EditorAskRowBinder binder = new EditorAskRowBinder(catalog, history);
            ManagedAgentSession row = binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true);
            history.admit(ROOT.toString(), new EditorAskRecord(EditorAskRecord.newId(), 0, row.id(), "a.txt",
                    new EditorAskRecord.TextRange(0, 1, 0, 0, 0, 1), "x", "q", Instant.EPOCH,
                    EditorAskRecord.Status.ANSWERED, null, "a", Instant.EPOCH, null)).join();
            ManagedAgentSession mirror = binder.reserve(ephemeralCandidate(ROOT), false);
            history.admit(ROOT.toString(), new EditorAskRecord(EditorAskRecord.newId(), 1, mirror.id(), "a.txt",
                    new EditorAskRecord.TextRange(0, 1, 0, 0, 0, 1), "x", "q2", Instant.EPOCH.plusSeconds(1),
                    EditorAskRecord.Status.AWAITING, null, null, null, null)).join();
            // The record is unsettled in this process: adoption is refused until it settles.
            assertThrows(RuntimeException.class,
                    () -> binder.reserve(EditorAskCoordinatorTest.candidate(ROOT), true));
        }
    }
}
