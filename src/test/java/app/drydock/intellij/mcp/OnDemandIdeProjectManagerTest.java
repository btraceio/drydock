package app.drydock.intellij.mcp;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryCatalog;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SessionWorkspace;
import app.drydock.domain.WorkspaceBoxBinding;
import app.drydock.intellij.mcp.OnDemandIdeProjectManager.Environment;
import app.drydock.intellij.mcp.OnDemandIdeProjectManager.OpenProject;
import app.drydock.mcp.IdeProjectOpenerDelegate.Outcome;
import app.drydock.mcp.McpToolException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OnDemandIdeProjectManagerTest {

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration delta) {
            now = now.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private record FakeProject(Path canonicalBasePath) implements OpenProject {
    }

    private static final class FakeEnvironment implements Environment {
        final Map<Path, FakeProject> open = new ConcurrentHashMap<>();
        final Set<Path> hasEditors = ConcurrentHashMap.newKeySet();
        final List<Path> closed = new CopyOnWriteArrayList<>();
        final AtomicInteger openCalls = new AtomicInteger();
        final AtomicReference<Optional<OpenProject>> focused = new AtomicReference<>(Optional.empty());
        final AtomicReference<Optional<OpenProject>> lastRestoredFocus = new AtomicReference<>(Optional.empty());
        volatile CountDownLatch openEntered;
        volatile CountDownLatch releaseOpen;

        @Override
        public List<OpenProject> openProjects() {
            return new ArrayList<>(open.values());
        }

        @Override
        public Optional<OpenProject> focusedProject() {
            return focused.get();
        }

        @Override
        public Optional<OpenProject> openProjectEphemerally(Path worktree, Optional<OpenProject> restoreFocusTo) {
            openCalls.incrementAndGet();
            lastRestoredFocus.set(restoreFocusTo);
            CountDownLatch entered = openEntered;
            if (entered != null) {
                entered.countDown();
            }
            CountDownLatch gate = releaseOpen;
            if (gate != null) {
                try {
                    gate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            FakeProject project = new FakeProject(RepositoryCatalog.canonicalize(worktree));
            open.put(project.canonicalBasePath(), project);
            return Optional.of(project);
        }

        @Override
        public boolean hasOpenEditors(OpenProject project) {
            return hasEditors.contains(project.canonicalBasePath());
        }

        @Override
        public void closeProject(OpenProject project) {
            open.remove(project.canonicalBasePath());
            closed.add(project.canonicalBasePath());
        }

        @Override
        public boolean isDirectory(Path path) {
            return Files.isDirectory(path);
        }
    }

    private static ManagedAgentSession localSession(Path worktree) {
        return new ManagedAgentSession.Builder(
                ManagedSessionId.newId(),
                RepositoryId.newId(),
                "test-session",
                new AgentBinding(AgentKind.PI, Optional.empty(), Optional.empty()),
                new SessionWorkspace(worktree, Optional.empty(), false),
                Instant.parse("2026-10-01T10:00:00Z"))
                .status(SessionStatus.RUNNING)
                .build();
    }

    @Test
    void opensWorktreeEphemerallyAndRestoresFocus(@TempDir Path dir) throws Exception {
        Path mainRepo = Files.createDirectory(dir.resolve("main"));
        Path worktree = Files.createDirectory(dir.resolve("wt-1"));
        FakeEnvironment env = new FakeEnvironment();
        FakeProject mainProject = new FakeProject(RepositoryCatalog.canonicalize(mainRepo));
        env.open.put(mainProject.canonicalBasePath(), mainProject);
        env.focused.set(Optional.of(mainProject));

        ManagedAgentSession session = localSession(worktree);
        MutableClock clock = new MutableClock(Instant.parse("2026-10-01T10:00:00Z"));
        try (OnDemandIdeProjectManager mgr = new OnDemandIdeProjectManager(
                () -> List.of(session), env, clock, Duration.ofMinutes(20), false)) {
            Outcome outcome = mgr.openForSession(session.id());
            assertTrue(outcome.opened());
            assertFalse(outcome.alreadyOpen());
            assertEquals(Optional.of(mainProject), env.lastRestoredFocus.get());
            assertTrue(mgr.isTrackedEphemeral(worktree));
        }
    }

    @Test
    void alreadyOpenUserProjectIsNeverTrackedOrAutoClosed(@TempDir Path dir) throws Exception {
        Path worktree = Files.createDirectory(dir.resolve("wt-user"));
        FakeEnvironment env = new FakeEnvironment();
        FakeProject userProject = new FakeProject(RepositoryCatalog.canonicalize(worktree));
        env.open.put(userProject.canonicalBasePath(), userProject);

        ManagedAgentSession session = localSession(worktree);
        MutableClock clock = new MutableClock(Instant.parse("2026-10-01T10:00:00Z"));
        try (OnDemandIdeProjectManager mgr = new OnDemandIdeProjectManager(
                () -> List.of(session), env, clock, Duration.ofMinutes(20), false)) {
            Outcome outcome = mgr.openForSession(session.id());
            assertFalse(outcome.opened());
            assertTrue(outcome.alreadyOpen());
            assertEquals(0, env.openCalls.get());
            assertFalse(mgr.isTrackedEphemeral(worktree));

            clock.advance(Duration.ofHours(2));
            mgr.sweepIdle();
            mgr.sessionDone(session.id(), worktree);
            assertTrue(env.closed.isEmpty());
            assertTrue(env.open.containsKey(userProject.canonicalBasePath()));
        }
    }

    @Test
    void refusesRemoteAndMissingDirectorySessions(@TempDir Path dir) {
        FakeEnvironment env = new FakeEnvironment();
        Path missing = dir.resolve("does-not-exist");
        ManagedAgentSession missingSession = localSession(missing);
        ManagedAgentSession remoteSession = new ManagedAgentSession.Builder(
                ManagedSessionId.newId(),
                RepositoryId.newId(),
                "remote",
                new AgentBinding(AgentKind.PI, Optional.empty(), Optional.empty()),
                new SessionWorkspace(dir, Optional.empty(), false),
                Instant.parse("2026-10-01T10:00:00Z"))
                .status(SessionStatus.RUNNING)
                .workspaceBox(Optional.of(new WorkspaceBoxBinding("box-1", "/home/user/wt")))
                .build();

        MutableClock clock = new MutableClock(Instant.parse("2026-10-01T10:00:00Z"));
        try (OnDemandIdeProjectManager mgr = new OnDemandIdeProjectManager(
                () -> List.of(missingSession, remoteSession), env, clock, Duration.ofMinutes(20), false)) {
            assertThrows(McpToolException.class, () -> mgr.openForSession(missingSession.id()));
            assertThrows(McpToolException.class, () -> mgr.openForSession(remoteSession.id()));
            assertThrows(McpToolException.class, () -> mgr.openForSession(ManagedSessionId.newId()));
        }
    }

    @Test
    void concurrentOpensForSameWorktreeDeduplicate(@TempDir Path dir) throws Exception {
        Path worktree = Files.createDirectory(dir.resolve("wt-concurrent"));
        FakeEnvironment env = new FakeEnvironment();
        env.openEntered = new CountDownLatch(1);
        env.releaseOpen = new CountDownLatch(1);

        ManagedAgentSession session = localSession(worktree);
        MutableClock clock = new MutableClock(Instant.parse("2026-10-01T10:00:00Z"));
        try (OnDemandIdeProjectManager mgr = new OnDemandIdeProjectManager(
                () -> List.of(session), env, clock, Duration.ofMinutes(20), false);
             ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Outcome> first = pool.submit(() -> mgr.openForSession(session.id()));
            assertTrue(env.openEntered.await(5, TimeUnit.SECONDS));
            Future<Outcome> second = pool.submit(() -> mgr.openForSession(session.id()));
            Thread.sleep(50);
            env.releaseOpen.countDown();

            assertTrue(first.get(5, TimeUnit.SECONDS).opened());
            assertTrue(second.get(5, TimeUnit.SECONDS).opened());
            assertEquals(1, env.openCalls.get());
        }
    }

    @Test
    void sessionDoneClosesEphemeralUnlessAnotherSessionOrEditorHoldsIt(@TempDir Path dir) throws Exception {
        Path wt1 = Files.createDirectory(dir.resolve("wt-1"));
        Path wt2 = Files.createDirectory(dir.resolve("wt-2"));
        FakeEnvironment env = new FakeEnvironment();
        ManagedAgentSession s1 = localSession(wt1);
        ManagedAgentSession s2 = localSession(wt1);
        ManagedAgentSession s3 = localSession(wt2);
        List<ManagedAgentSession> live = new ArrayList<>(List.of(s1, s2, s3));

        MutableClock clock = new MutableClock(Instant.parse("2026-10-01T10:00:00Z"));
        try (OnDemandIdeProjectManager mgr = new OnDemandIdeProjectManager(
                () -> List.copyOf(live), env, clock, Duration.ofMinutes(20), false)) {
            mgr.openForSession(s1.id());
            mgr.openForSession(s3.id());

            // s1 finishes, but s2 still uses wt1 -> keep open.
            live.remove(s1);
            mgr.sessionDone(s1.id(), wt1);
            assertTrue(env.closed.isEmpty());

            // s2 finishes -> wt1 closes.
            live.remove(s2);
            mgr.sessionDone(s2.id(), wt1);
            assertEquals(List.of(RepositoryCatalog.canonicalize(wt1)), env.closed);
            assertFalse(mgr.isTrackedEphemeral(wt1));

            // User opened an editor in wt2 -> s3 finishes, wt2 promoted and NOT closed.
            env.hasEditors.add(RepositoryCatalog.canonicalize(wt2));
            live.remove(s3);
            mgr.sessionDone(s3.id(), wt2);
            assertEquals(1, env.closed.size());
            assertFalse(mgr.isTrackedEphemeral(wt2));
        }
    }

    @Test
    void idleSweepRespectsTtlKeepaliveAndOpenEditors(@TempDir Path dir) throws Exception {
        Path wtIdle = Files.createDirectory(dir.resolve("wt-idle"));
        Path wtActive = Files.createDirectory(dir.resolve("wt-active"));
        Path wtEdited = Files.createDirectory(dir.resolve("wt-edited"));
        FakeEnvironment env = new FakeEnvironment();
        ManagedAgentSession sIdle = localSession(wtIdle);
        ManagedAgentSession sActive = localSession(wtActive);
        ManagedAgentSession sEdited = localSession(wtEdited);

        MutableClock clock = new MutableClock(Instant.parse("2026-10-01T10:00:00Z"));
        try (OnDemandIdeProjectManager mgr = new OnDemandIdeProjectManager(
                () -> List.of(sIdle, sActive, sEdited), env, clock, Duration.ofMinutes(20), false)) {
            mgr.openForSession(sIdle.id());
            mgr.openForSession(sActive.id());
            mgr.openForSession(sEdited.id());

            // 15 minutes later: refresh wtActive, nothing expires yet.
            clock.advance(Duration.ofMinutes(15));
            Outcome keepalive = mgr.openForSession(sActive.id());
            assertTrue(keepalive.alreadyOpen());
            mgr.sweepIdle();
            assertTrue(env.closed.isEmpty());

            // User opens a file in wtEdited.
            env.hasEditors.add(RepositoryCatalog.canonicalize(wtEdited));

            // 6 more minutes (21m total since open, 6m since wtActive keepalive):
            // wtIdle closes, wtEdited is promoted (not closed), wtActive stays open.
            clock.advance(Duration.ofMinutes(6));
            mgr.sweepIdle();
            assertEquals(List.of(RepositoryCatalog.canonicalize(wtIdle)), env.closed);
            assertFalse(mgr.isTrackedEphemeral(wtIdle));
            assertFalse(mgr.isTrackedEphemeral(wtEdited));
            assertTrue(mgr.isTrackedEphemeral(wtActive));
            assertTrue(env.open.containsKey(RepositoryCatalog.canonicalize(wtEdited)));
            assertTrue(env.open.containsKey(RepositoryCatalog.canonicalize(wtActive)));
        }
    }
}
