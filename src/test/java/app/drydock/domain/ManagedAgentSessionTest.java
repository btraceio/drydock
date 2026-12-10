package app.drydock.domain;

import app.drydock.domain.SessionWorkspace;
import app.drydock.domain.PrLink;
import app.drydock.domain.AgentBinding;
import app.drydock.agent.api.AgentKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedAgentSessionTest {

    @TempDir
    Path tempDir;

    private ManagedAgentSession sessionAt(Path workingDirectory) {
        return new ManagedAgentSession(
                ManagedSessionId.newId(), RepositoryId.newId(), "example session",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(workingDirectory, Optional.empty(), true),
                SessionStatus.INACTIVE, Instant.now(), Instant.now(), Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty());
    }

    @Test
    void acceptsAbsoluteNormalizedWorkingDirectory() {
        Path dir = tempDir.toAbsolutePath().normalize();
        ManagedAgentSession session = sessionAt(dir);
        assertEquals(dir, session.workingDirectory());
    }

    @Test
    void rejectsRelativeWorkingDirectory() {
        assertThrows(IllegalArgumentException.class, () -> sessionAt(Path.of("relative/path")));
    }

    @Test
    void rejectsNonNormalizedWorkingDirectory() {
        Path notNormalized = tempDir.toAbsolutePath().resolve("child/../child");
        assertThrows(IllegalArgumentException.class, () -> sessionAt(notNormalized));
    }

    @Test
    void rejectsNonNormalizedWorktreeRoot() {
        Path dir = tempDir.toAbsolutePath().normalize();
        Path notNormalized = tempDir.toAbsolutePath().resolve("child/../child");
        assertThrows(IllegalArgumentException.class, () -> new ManagedAgentSession(
                ManagedSessionId.newId(), RepositoryId.newId(), "example",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(dir, Optional.of(notNormalized), true),
                SessionStatus.INACTIVE, Instant.now(), Instant.now(), Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty()));
    }

    @Test
    void rejectsBlankDisplayName() {
        Path dir = tempDir.toAbsolutePath().normalize();
        assertThrows(IllegalArgumentException.class, () -> new ManagedAgentSession(
                ManagedSessionId.newId(), RepositoryId.newId(), "   ",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(dir, Optional.empty(), true),
                SessionStatus.INACTIVE, Instant.now(), Instant.now(), Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty()));
    }

    @Test
    void withStatusPreservesOtherFieldsAndKeepsIdentifiersDistinct() {
        Path dir = tempDir.toAbsolutePath().normalize();
        ManagedAgentSession original = sessionAt(dir)
                .withAgentSessionId(Optional.of("claude-session-id-123"))
                .withAgentSessionName(Optional.of("my-named-session"));

        ManagedAgentSession updated = original.withStatus(SessionStatus.RUNNING);

        assertEquals(SessionStatus.RUNNING, updated.status());
        assertEquals(original.id(), updated.id());
        assertEquals(original.repositoryId(), updated.repositoryId());
        // The application session id, the Claude Code session id, and the
        // Claude Code session name must all remain independently addressable
        // and none of them collapses into another (plan section 10.2).
        assertTrue(updated.id().value().toString().length() > 0);
        assertEquals("claude-session-id-123", updated.agentSessionId().orElseThrow());
        assertEquals("my-named-session", updated.agentSessionName().orElseThrow());
    }

    @Test
    void withLastExitCodeAndWorkingDirectoryPreserveOtherFields() {
        Path dir = tempDir.toAbsolutePath().normalize();
        ManagedAgentSession original = sessionAt(dir);

        ManagedAgentSession reassigned = original.withWorkingDirectory(dir).withLastExitCode(Optional.of(1));

        assertEquals(1, reassigned.lastExitCode().orElseThrow());
        assertEquals(original.displayName(), reassigned.displayName());
    }

    @Test
    void withPrSetsStateAndNumberTogetherAndPreservesOtherFields() {
        Path dir = tempDir.toAbsolutePath().normalize();
        ManagedAgentSession original = sessionAt(dir);

        ManagedAgentSession withPr = original.withPr(PrState.OPEN, Optional.of(128));

        assertEquals(PrState.OPEN, withPr.prState());
        assertEquals(128, withPr.prNumber().orElseThrow());
        assertEquals(original.id(), withPr.id());
        assertEquals(original.displayName(), withPr.displayName());
    }

    @Test
    void otherWithersPreservePrStateAndNumber() {
        Path dir = tempDir.toAbsolutePath().normalize();
        ManagedAgentSession original = sessionAt(dir).withPr(PrState.MERGED, Optional.of(7));

        ManagedAgentSession renamed = original.withDisplayName("renamed").withStatus(SessionStatus.RUNNING);

        assertEquals(PrState.MERGED, renamed.prState());
        assertEquals(7, renamed.prNumber().orElseThrow());
    }

    @Test
    void withWorktreeRootPreservesOtherFieldsAndValidatesPath() {
        Path dir = tempDir.toAbsolutePath().normalize();
        ManagedAgentSession original = sessionAt(dir);

        ManagedAgentSession tagged = original.withWorktreeRoot(Optional.of(dir));
        assertEquals(dir, tagged.worktreeRoot().orElseThrow());
        assertEquals(original.id(), tagged.id());

        Path notNormalized = tempDir.toAbsolutePath().resolve("child/../child");
        assertThrows(IllegalArgumentException.class, () -> original.withWorktreeRoot(Optional.of(notNormalized)));
    }

    @Test
    void withDisplayNameLeavesNamePinnedUnchanged() {
        // Renaming is not pinning: only an explicit withNamePinned(true) call
        // (a human's confirmed rename) may set the pin.
        Path dir = tempDir.toAbsolutePath().normalize();
        ManagedAgentSession pinned = sessionAt(dir).withNamePinned(true);

        assertTrue(pinned.withDisplayName("new name").namePinned());
        assertFalse(sessionAt(dir).withDisplayName("new name").namePinned());
    }

    @Test
    void withNamePinnedPreservesOtherFields() {
        Path dir = tempDir.toAbsolutePath().normalize();
        ManagedAgentSession original = sessionAt(dir);

        ManagedAgentSession pinned = original.withNamePinned(true);

        assertTrue(pinned.namePinned());
        assertEquals(original.displayName(), pinned.displayName());
        assertEquals(original.id(), pinned.id());
    }

    @Test
    void agentKindDefaultsAreCarriedThroughWithers() {
        ManagedAgentSession session = new ManagedAgentSession(
                ManagedSessionId.newId(), RepositoryId.newId(), "Session 1",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp").toAbsolutePath(), Optional.empty(), true),
                SessionStatus.INACTIVE, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty());
        assertEquals(AgentKind.CODEX, session.withAgentKind(AgentKind.CODEX).agentKind());
        assertEquals(Optional.of("x"), session.withAgentSessionId(Optional.of("x")).agentSessionId());
    }

    // ---- the workspace box binding -------------------------------------------

    @Test
    void builderSetsAndClearsTheWorkspaceBox() {
        Path dir = tempDir.toAbsolutePath().normalize();
        WorkspaceBoxBinding binding = new WorkspaceBoxBinding(
                "drydock-profiling-rt-ai-plugins", "/home/user/profiling-rt-ai-plugins");

        ManagedAgentSession remote = sessionAt(dir).toBuilder()
                .workspaceBox(Optional.of(binding)).build();
        assertEquals(Optional.of(binding), remote.workspaceBox());

        ManagedAgentSession cleared = remote.toBuilder().workspaceBox(Optional.empty()).build();
        assertEquals(Optional.empty(), cleared.workspaceBox());
    }

    @Test
    void aRemoteRowCarriesThePlaceholderWorkspaceWhateverWasSupplied() {
        // A row is remote iff the binding is present, and its workspace is
        // derived from the binding: the box's placeholder root, no local
        // worktree, and no branch this Mac created. A caller that supplies
        // a real local workspace alongside a binding cannot smuggle it in.
        Path dir = tempDir.toAbsolutePath().normalize();
        WorkspaceBoxBinding binding = new WorkspaceBoxBinding("drydock-box", "/home/user/clone");
        ManagedAgentSession remote = sessionAt(dir).toBuilder()
                .workspaceBox(Optional.of(binding))
                .workspace(new SessionWorkspace(dir, Optional.of(dir), true))
                .build();

        assertEquals(binding.sshRemote().placeholderRoot(), remote.workingDirectory());
        assertTrue(remote.worktreeRoot().isEmpty());
        assertFalse(remote.branchCreatedHere());
        assertEquals(Optional.of(binding), remote.workspaceBox());
    }

    @Test
    void delegatingConstructorsPassAnEmptyWorkspaceBox() {
        Path dir = tempDir.toAbsolutePath().normalize();
        // Today's canonical signature (sixteen arguments) — every existing
        // construction site — still compiles and yields a local row.
        ManagedAgentSession full = new ManagedAgentSession(
                ManagedSessionId.newId(), RepositoryId.newId(), "full session",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(dir, Optional.empty(), true),
                SessionStatus.INACTIVE, Instant.now(), Instant.now(), Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty(),
                false, Optional.empty(), false, false);
        assertEquals(Optional.empty(), full.workspaceBox());

        // And the shorter delegating forms.
        assertEquals(Optional.empty(), sessionAt(dir).workspaceBox());
    }

    @Test
    void aBindingIsRejectedUnlessTheNameValidatesAndThePathIsAbsolute() {
        assertThrows(IllegalArgumentException.class,
                () -> new WorkspaceBoxBinding("Not_A_Box_Name", "/home/user/clone"));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkspaceBoxBinding("drydock-box", "relative/clone"));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkspaceBoxBinding("drydock-box", ""));

        // The box's ssh alias is workspace-<name>, with the box path.
        WorkspaceBoxBinding binding = new WorkspaceBoxBinding("drydock-box", "/home/user/clone");
        assertEquals(new SshRemote("workspace-drydock-box", "/home/user/clone"), binding.sshRemote());
    }
}
