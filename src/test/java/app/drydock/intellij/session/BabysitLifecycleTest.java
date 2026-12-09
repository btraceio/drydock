package app.drydock.intellij.session;

import app.drydock.agent.api.AgentKind;
import app.drydock.agent.api.SessionIdStrategy;
import app.drydock.intellij.session.BabysitLifecycle.BabysitLaunch;
import app.drydock.intellij.session.BabysitLifecycle.BabysitStartCancelledException;
import app.drydock.intellij.session.BabysitLifecycle.BabysitStartRefusedException;
import app.drydock.intellij.session.BabysitLifecycle.BabysitStarted;
import app.drydock.intellij.session.DrydockSessionServiceTest.Harness;
import app.drydock.intellij.session.DrydockSessionServiceTest.RecordingProvider;
import app.drydock.babysit.BabysitInstructions;
import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitStartRefusal;
import app.drydock.babysit.BabysitState;
import app.drydock.babysit.BabysitStateTransforms;
import app.drydock.babysit.BabysitWriteGuard;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionActivity;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionStatus;
import app.drydock.git.GitCommandFailedException;
import app.drydock.git.GitExecutableNotFoundException;
import app.drydock.git.GitStatusService;
import app.drydock.git.WorktreeNaming;
import app.drydock.git.WorktreeDirectoryExistsException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static app.drydock.intellij.session.DrydockSessionServiceTest.TIMEOUT_SECONDS;
import static app.drydock.intellij.session.DrydockSessionServiceTest.flushSharedStores;
import static app.drydock.intellij.session.DrydockSessionServiceTest.rootCause;
import static app.drydock.intellij.session.DrydockSessionServiceTest.harness;
import static app.drydock.intellij.session.DrydockSessionServiceTest.persisted;
import static app.drydock.intellij.session.DrydockSessionServiceTest.persistedOrNull;
import static app.drydock.intellij.session.DrydockSessionServiceTest.persistRemoteSession;
import static app.drydock.intellij.session.DrydockSessionServiceTest.persistSession;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The babysitting lifecycle's parity suite: the same scenarios that guarded
 * the flow while it lived on {@code DrydockSessionService}, now against
 * {@link BabysitLifecycle} through the service's delegating entry points.
 * The service test's shared harness ({@code Harness}, {@code
 * RecordingProvider}, the persisted-row helpers) is reused as is.
 */
final class BabysitLifecycleTest {

    @AfterEach
    void flushStores() {
        flushSharedStores();
    }

    // ---- babysitting -------------------------------------------------------------

    private static final String BABYSIT_BRANCH = "feature/x";
    private static final String BABYSIT_BASE = "1111111111111111111111111111111111111111";

    /** A babysitting git seam that never runs git: it records, and creates directories for real. */
    static final class FakeBabysitGit implements BabysitGit {

        private final Path base;
        final List<List<Object>> adds = new CopyOnWriteArrayList<>();
        final List<Path> removed = new CopyOnWriteArrayList<>();
        final List<Path> pruned = new CopyOnWriteArrayList<>();
        final List<String> tipsAsked = new CopyOnWriteArrayList<>();
        volatile RuntimeException addFailure;
        volatile RuntimeException tipFailure;
        /** Runs inside the worktree add, before it completes: what lands while git works. */
        volatile Runnable duringAdd = () -> { };
        volatile GitStatusService.RemoteBranchTip tip =
                new GitStatusService.RemoteBranchTip(Optional.of(BABYSIT_BASE), Optional.empty());

        FakeBabysitGit(Path base) {
            this.base = base;
        }

        @Override public Path directoryFor(String repositoryName, int prNumber) {
            return WorktreeNaming.babysitterDirectory(base.resolve("wt"), repositoryName, prNumber);
        }

        @Override public GitStatusService.DetachedWorktree addDetached(Path repositoryRoot, Path directory,
                                                                     String branch) {
            adds.add(List.of(repositoryRoot, directory, branch));
            duringAdd.run();
            if (addFailure != null) {
                throw addFailure;
            }
            try {
                Files.createDirectories(directory);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            return new GitStatusService.DetachedWorktree(directory, BABYSIT_BASE, Optional.empty());
        }

        @Override public void removeQuietly(Path repositoryRoot, Path directory) {
            removed.add(directory);
        }

        @Override public void pruneQuietly(Path repositoryRoot) {
            pruned.add(repositoryRoot);
        }

        @Override public GitStatusService.RemoteBranchTip remoteTip(Path repositoryRoot, String branch) {
            tipsAsked.add(branch);
            if (tipFailure != null) {
                throw tipFailure;
            }
            return tip;
        }
    }

    private static ManagedAgentSession persistWatched(Harness harness) {
        return persistSession(harness, AgentKind.CLAUDE, "Watched \"work\"\nline two",
                new AgentBinding(AgentKind.CLAUDE, Optional.of("conv-watched"), Optional.empty()),
                harness.base, SessionStatus.INACTIVE, Instant.parse("2026-08-12T10:00:00Z"));
    }

    private static BabysitStartRefusal refusalOf(CompletableFuture<?> future) {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        Throwable cause = rootCause(failure);
        assertTrue(cause instanceof BabysitStartRefusedException, String.valueOf(cause));
        return ((BabysitStartRefusedException) cause).reason();
    }

    @Test
    void aBabysitterIsPairedThenLaunchedAsTheWatchedKindInItsOwnDetachedWorktree(@TempDir Path base)
            throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        FakeBabysitGit git = new FakeBabysitGit(base);
        DrydockSessionService service = harness.babysitService(git, provider);
        ManagedAgentSession watched = persistWatched(harness);
        Path instructions = base.resolve("babysit").resolve("instructions.md");

        BabysitLaunch launch = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                instructions).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        BabysitStarted started = launch.started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        Path directory = WorktreeNaming.babysitterDirectory(base.resolve("wt"), "repo", 42).toAbsolutePath().normalize();
        assertEquals(List.of(new BabysitPairing(started.babysitter().id(), watched.id(), watched.repositoryId(), 42,
                BabysitState.WATCHING)), harness.store.state().pairings());
        assertEquals(launch.pairing(), harness.store.state().pairings().get(0));
        assertEquals(List.of(List.of(base, directory, BABYSIT_BRANCH)), git.adds,
                "the worktree is cut from the watched session's main checkout");
        assertEquals(BABYSIT_BASE, started.worktree().baseCommit());
        ManagedAgentSession row = persisted(harness, started.babysitter().id());
        assertEquals(SessionStatus.RUNNING, row.status());
        assertEquals(AgentKind.CLAUDE, row.agentKind());
        assertEquals(SessionMode.WRITES, row.mode());
        assertEquals(directory, row.workingDirectory());
        assertEquals(Optional.of(directory), row.worktreeRoot());
        assertFalse(row.branchCreatedHere(), "the babysitter owns no branch");
        assertEquals("babysit PR #42", row.displayName());
        assertEquals(harness.repository.id(), row.repositoryId());
        assertEquals(directory, harness.consoles.opens.get(0).workingDirectory());
        String prompt = provider.createContexts.get(0).initialPrompt().orElseThrow();
        assertTrue(prompt.contains("#42"), prompt);
        assertTrue(prompt.contains(instructions.toAbsolutePath().normalize().toString()), prompt);
        assertTrue(prompt.contains(watched.id().toString()), prompt);
        assertFalse(prompt.contains("\n"), "the pointer is one paragraph: " + prompt);
        assertTrue(prompt.contains("Watched work line two"), "the name is flattened: " + prompt);
        assertEquals(BabysitInstructions.baseline(42, BABYSIT_BRANCH), Files.readString(instructions),
                "the start writes the baseline instructions the first prompt points at");
        harness.store.flush();
    }

    @Test
    void aSecondBabysitterForTheSameSessionIsRefusedAndChangesNothing(@TempDir Path base) throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        FakeBabysitGit git = new FakeBabysitGit(base);
        DrydockSessionService service = harness.babysitService(git, provider);
        ManagedAgentSession watched = persistWatched(harness);
        service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH, base.resolve("i.md"))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS).started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        int sessions = harness.store.state().sessions().size();

        assertEquals(BabysitStartRefusal.ALREADY_BABYSAT,
                refusalOf(service.startBabysitter(watched.id(), 43, BABYSIT_BRANCH, base.resolve("i.md"))));

        assertEquals(1, harness.store.state().pairings().size());
        assertEquals(sessions, harness.store.state().sessions().size());
        assertEquals(1, git.adds.size());
        assertEquals(1, provider.createContexts.size());
        harness.store.flush();
    }

    @Test
    void eachRefusalIsNamedAndTouchesNothing(@TempDir Path base) throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        FakeBabysitGit git = new FakeBabysitGit(base);
        DrydockSessionService service = harness.babysitService(git, provider);
        ManagedAgentSession watched = persistWatched(harness);
        ManagedAgentSession remote = persistRemoteSession(harness,
                new AgentBinding(AgentKind.CLAUDE, Optional.of("conv-7"), Optional.empty()),
                SessionStatus.IDLE, false);
        ManagedAgentSession otherWatched = persistWatched(harness);
        ManagedAgentSession babysitter = persistWatched(harness);
        harness.store.update(state -> state.withPairings(List.of(new BabysitPairing(babysitter.id(),
                otherWatched.id(), harness.repository.id(), 9, BabysitState.WATCHING))));

        ManagedAgentSession terminal = persistSession(harness, AgentKind.TERMINAL, "shell",
                AgentBinding.unlaunched(AgentKind.TERMINAL), harness.base, SessionStatus.INACTIVE,
                Instant.parse("2026-08-12T10:00:00Z"));
        Path instructions = base.resolve("babysit").resolve("refused-instructions.md");

        assertEquals(BabysitStartRefusal.WATCHED_UNKNOWN,
                refusalOf(service.startBabysitter(ManagedSessionId.newId(), 42, BABYSIT_BRANCH, instructions)));
        assertEquals(BabysitStartRefusal.WATCHED_REMOTE,
                refusalOf(service.startBabysitter(remote.id(), 42, BABYSIT_BRANCH, instructions)));
        assertEquals(BabysitStartRefusal.WATCHED_IS_TERMINAL,
                refusalOf(service.startBabysitter(terminal.id(), 42, BABYSIT_BRANCH, instructions)));
        assertEquals(BabysitStartRefusal.WATCHED_IS_BABYSITTER,
                refusalOf(service.startBabysitter(babysitter.id(), 42, BABYSIT_BRANCH, instructions)));
        assertEquals(BabysitStartRefusal.INVALID_PR_BRANCH,
                refusalOf(service.startBabysitter(watched.id(), 42, "--upload-pack=evil", instructions)));
        Files.createDirectories(git.directoryFor("repo", 42));
        assertEquals(BabysitStartRefusal.WORKTREE_EXISTS,
                refusalOf(service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH, instructions)));

        assertFalse(Files.exists(instructions), "a refused start leaves no instructions file behind");
        assertEquals(1, harness.store.state().pairings().size(), "only the seeded pairing");
        assertTrue(git.adds.isEmpty());
        assertTrue(provider.createContexts.isEmpty());
        assertTrue(harness.consoles.opens.isEmpty());
        harness.store.flush();
    }

    @Test
    void aWorktreeAddKilledMidwayRollsBackThePairingAndRemovesWhatItMayHaveLeft(@TempDir Path base)
            throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        FakeBabysitGit git = new FakeBabysitGit(base);
        git.addFailure = new GitCommandFailedException(List.of("git", "worktree", "add"), -1, "timed out",
                GitCommandFailedException.Outcome.UNKNOWN);
        DrydockSessionService service = harness.babysitService(git, provider);
        ManagedAgentSession watched = persistWatched(harness);
        int sessions = harness.store.state().sessions().size();

        BabysitLaunch launch = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                base.resolve("i.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> launch.started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        assertTrue(rootCause(failure) instanceof GitCommandFailedException, String.valueOf(failure));
        assertEquals(List.of(), harness.store.state().pairings());
        assertEquals(sessions, harness.store.state().sessions().size(), "no babysitter row was ever persisted");
        assertEquals(List.of(git.directoryFor("repo", 42).toAbsolutePath().normalize()), git.removed);
        assertEquals(List.of(base), git.pruned, "a stale worktree entry is pruned after the interrupted add");
        assertTrue(provider.createContexts.isEmpty());
        // The engagement can be started again once the cause is gone.
        git.addFailure = null;
        service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH, base.resolve("i.md"))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS).started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals(1, harness.store.state().pairings().size());
        harness.store.flush();
    }

    @Test
    void aWorktreeThatWasNotOursIsNeverRemovedOnRollBack(@TempDir Path base) throws Exception {
        Harness harness = harness(base);
        FakeBabysitGit git = new FakeBabysitGit(base);
        git.addFailure = new WorktreeDirectoryExistsException(base.resolve("raced"));
        DrydockSessionService service = harness.babysitService(git, new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events));
        ManagedAgentSession watched = persistWatched(harness);

        BabysitLaunch launch = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                base.resolve("i.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThrows(ExecutionException.class, () -> launch.started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        assertEquals(List.of(), harness.store.state().pairings());
        assertEquals(List.of(), git.removed);
        harness.store.flush();
    }

    @Test
    void aFailedLaunchForgetsTheBabysitterRowItsPairingAndItsWorktree(@TempDir Path base) throws Exception {
        Harness harness = harness(base);
        // Unsupported: the row persists, then the plan is refused (AC11).
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, false, true, null, harness.events);
        FakeBabysitGit git = new FakeBabysitGit(base);
        DrydockSessionService service = harness.babysitService(git, provider);
        ManagedAgentSession watched = persistWatched(harness);
        int sessions = harness.store.state().sessions().size();

        BabysitLaunch launch = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                base.resolve("i.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThrows(ExecutionException.class, () -> launch.started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        assertEquals(List.of(), harness.store.state().pairings());
        assertEquals(sessions, harness.store.state().sessions().size(), "the FAILED babysitter row is forgotten");
        assertNull(persistedOrNull(harness, launch.pairing().babysitterId()));
        assertEquals(List.of(git.directoryFor("repo", 42).toAbsolutePath().normalize()), git.removed);
        assertEquals(List.of(), git.pruned, "an add that completed left no stale entry to prune");
        assertTrue(harness.consoles.opens.isEmpty());
        harness.store.flush();
    }

    /** Stop Babysitting's state write, alone: the Stop that found no agent to stop yet. */
    private static void stopInStateOnly(Harness harness) {
        harness.store.update(state -> state.withPairings(state.pairings().stream()
                .map(pairing -> new BabysitPairing(pairing.babysitterId(), pairing.watchedId(), pairing.repositoryId(),
                        pairing.prNumber(), BabysitState.STOPPED))
                .toList()));
    }

    @Test
    void aStopThatWinsDuringTheWorktreeAddCancelsTheLaunchAndRemovesTheWorktree(@TempDir Path base)
            throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        FakeBabysitGit git = new FakeBabysitGit(base);
        git.duringAdd = () -> stopInStateOnly(harness);
        DrydockSessionService service = harness.babysitService(git, provider);
        ManagedAgentSession watched = persistWatched(harness);
        int sessions = harness.store.state().sessions().size();

        BabysitLaunch launch = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                base.resolve("i.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> launch.started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        assertTrue(rootCause(failure) instanceof BabysitStartCancelledException,
                String.valueOf(failure));
        assertTrue(harness.consoles.opens.isEmpty(), "no agent launched for a stopped engagement");
        assertTrue(provider.createContexts.isEmpty());
        assertEquals(List.of(git.directoryFor("repo", 42).toAbsolutePath().normalize()), git.removed,
                "the worktree this start created is rolled back");
        assertEquals(List.of(), harness.store.state().pairings());
        assertEquals(sessions, harness.store.state().sessions().size(), "no babysitter row");
        harness.store.flush();
    }

    @Test
    void deletingTheWatchedSessionDuringTheWorktreeAddCancelsTheLaunch(@TempDir Path base) throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        FakeBabysitGit git = new FakeBabysitGit(base);
        DrydockSessionService service = harness.babysitService(git, provider);
        ManagedAgentSession watched = persistWatched(harness);
        git.duringAdd = () -> harness.store.update(state -> BabysitStateTransforms.onSessionDeleted(state,
                watched.id()));

        BabysitLaunch launch = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                base.resolve("i.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> launch.started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        assertTrue(rootCause(failure) instanceof BabysitStartCancelledException,
                String.valueOf(failure));
        assertTrue(harness.consoles.opens.isEmpty());
        assertEquals(1, git.removed.size());
        harness.store.flush();
    }

    @Test
    void aStopThatLandsWhileTheAgentLaunchesStopsItOnceRegistered(@TempDir Path base) throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        FakeBabysitGit git = new FakeBabysitGit(base);
        DrydockSessionService service = harness.babysitService(git, provider);
        ManagedAgentSession watched = persistWatched(harness);
        CompletableFuture<Void> opening = new CompletableFuture<>();
        harness.consoles.pendingOpen = opening;

        BabysitLaunch launch = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                base.resolve("i.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (harness.consoles.opens.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, harness.consoles.opens.size(), "the console is opening");
        stopInStateOnly(harness);
        opening.complete(null);
        BabysitStarted started = launch.started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(List.of(started.babysitter().id()), harness.consoles.stopped,
                "the agent launched for a stopped engagement is stopped once registered");
        assertEquals(List.of(), git.removed, "a launched babysitter keeps its worktree, as after any Stop");
        harness.store.flush();
    }

    @Test
    void forgettingTheWatchedSessionEndsTheEngagementAndExpiresTheBabysitter(@TempDir Path base) throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        DrydockSessionService service = harness.babysitService(new FakeBabysitGit(base), provider);
        ManagedAgentSession watched = persistWatched(harness);
        ManagedAgentSession babysitter = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                        base.resolve("i.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS).babysitter();

        service.deleteSession(watched.id()).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(List.of(), harness.store.state().pairings());
        assertEquals(List.of(), harness.consoles.stopped);
        awaitGone(harness, babysitter.id(), "the babysitter's row goes with the engagement");
        assertEquals(List.of(watched.id(), babysitter.id()), harness.consoles.forgotten,
                "both consoles are forgotten, watched first");
        assertNull(persistedOrNull(harness, watched.id()));
        harness.store.flush();
    }

    @Test
    void forgettingTheBabysitterEndsTheEngagementAndLeavesTheWatchedSessionAlone(@TempDir Path base)
            throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        DrydockSessionService service = harness.babysitService(new FakeBabysitGit(base), provider);
        ManagedAgentSession watched = persistWatched(harness);
        ManagedAgentSession babysitter = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                        base.resolve("i.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS).babysitter();

        service.deleteSession(babysitter.id()).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(List.of(), harness.store.state().pairings());
        assertEquals(List.of(), harness.consoles.stopped);
        assertNotNull(persistedOrNull(harness, watched.id()));
        harness.store.flush();
    }

    @Test
    void stoppingBabysittingFromEitherSideEndsTheEngagementAndExpiresTheBabysitter(@TempDir Path base)
            throws Exception {
        Harness harness = harness(base);
        RecordingProvider provider = new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events);
        DrydockSessionService service = harness.babysitService(new FakeBabysitGit(base), provider);
        ManagedAgentSession watched = persistWatched(harness);
        ManagedAgentSession babysitter = service.startBabysitter(watched.id(), 42, BABYSIT_BRANCH,
                        base.resolve("i.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS).babysitter();

        Optional<BabysitPairing> stopped = service.stopBabysitting(watched.id())
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(Optional.of(babysitter.id()), stopped.map(BabysitPairing::babysitterId));
        awaitGone(harness, babysitter.id(),
                "the ended engagement's babysitter session is removed, agent and console with it");
        assertNotNull(persistedOrNull(harness, watched.id()));

        assertEquals(Optional.empty(), service.stopBabysitting(watched.id()).get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "nothing active is left to stop");
        assertEquals(Optional.empty(), service.stopBabysitting(babysitter.id()).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        // A fresh engagement, stopped from the babysitter's side this time.
        ManagedAgentSession second = service.startBabysitter(watched.id(), 43, BABYSIT_BRANCH,
                        base.resolve("j.md")).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .started().get(TIMEOUT_SECONDS, TimeUnit.SECONDS).babysitter();
        assertEquals(Optional.of(second.id()), service.stopBabysitting(second.id())
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS).map(BabysitPairing::babysitterId));
        awaitGone(harness, second.id(), "expiry works from the babysitter's side too");
        assertNotNull(persistedOrNull(harness, watched.id()));
        harness.store.flush();
    }

    /** The expiry removal runs off the stopped future; wait until the row is gone. */
    private static void awaitGone(Harness harness, ManagedSessionId id, String message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (persistedOrNull(harness, id) != null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertNull(persistedOrNull(harness, id), message);
    }

    @Test
    void theWriteGuardChecksTheWatchedSessionsTurnFirstThenTheFetchedTip(@TempDir Path base)
            throws Exception {
        Harness harness = harness(base);
        FakeBabysitGit git = new FakeBabysitGit(base);
        DrydockSessionService service = harness.babysitService(git, new RecordingProvider(
                AgentKind.CLAUDE, SessionIdStrategy.PRESET, null, true, true, null, harness.events));
        ManagedAgentSession watched = persistWatched(harness);
        BabysitPairing pairing = new BabysitPairing(ManagedSessionId.newId(), watched.id(),
                harness.repository.id(), 42, BabysitState.WATCHING);

        // A launch, resume or removal in flight is busy, and costs no fetch.
        harness.watchedActivity = id -> Optional.empty();
        // (the claim itself cannot be injected through the harness seam, so
        // the mid-turn activity below carries the busy answer; a live agent
        // process alone is NOT busy -- a TUI at its prompt is live for the
        // session's whole life)
        harness.liveExecution = id -> id.equals(watched.id());
        assertEquals(new BabysitWriteGuard.Verdict.Allowed(BABYSIT_BASE),
                service.babysitterMayWrite(pairing, BABYSIT_BRANCH, BABYSIT_BASE).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(List.of(BABYSIT_BRANCH), git.tipsAsked, "a live process alone is not a busy watched session");

        // An agent reported mid-turn is busy, and costs no fetch.
        harness.watchedActivity = id -> id.equals(watched.id())
                ? Optional.of(SessionActivity.BUSY) : Optional.empty();
        git.tipsAsked.clear();
        assertEquals(new BabysitWriteGuard.Verdict.WatchedBusy(),
                service.babysitterMayWrite(pairing, BABYSIT_BRANCH, BABYSIT_BASE).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(List.of(), git.tipsAsked, "a busy watched session costs no fetch");

        // A permission prompt is not a turn in flight; neither is an unknown
        // activity: the fetch answers, and the lease backstops the remote.
        for (SessionActivity idleLike : List.of(SessionActivity.IDLE, SessionActivity.NEEDS_ATTENTION,
                SessionActivity.UNKNOWN)) {
            harness.watchedActivity = id -> id.equals(watched.id()) ? Optional.of(idleLike) : Optional.empty();
            assertEquals(new BabysitWriteGuard.Verdict.Allowed(BABYSIT_BASE),
                    service.babysitterMayWrite(pairing, BABYSIT_BRANCH, BABYSIT_BASE)
                            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    String.valueOf(idleLike));
        }

        String moved = "2222222222222222222222222222222222222222";
        git.tip = new GitStatusService.RemoteBranchTip(Optional.of(moved), Optional.empty());
        assertEquals(new BabysitWriteGuard.Verdict.HeadMoved(moved, BABYSIT_BASE),
                service.babysitterMayWrite(pairing, BABYSIT_BRANCH, BABYSIT_BASE).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        git.tipFailure = new GitExecutableNotFoundException("PATH");
        assertTrue(service.babysitterMayWrite(pairing, BABYSIT_BRANCH, BABYSIT_BASE)
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS) instanceof BabysitWriteGuard.Verdict.GitFailed);

        BabysitPairing elsewhere = new BabysitPairing(pairing.babysitterId(), watched.id(), RepositoryId.newId(), 42,
                BabysitState.WATCHING);
        assertTrue(service.babysitterMayWrite(elsewhere, BABYSIT_BRANCH, BABYSIT_BASE)
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS) instanceof BabysitWriteGuard.Verdict.GitFailed);
        harness.store.flush();
    }

}
