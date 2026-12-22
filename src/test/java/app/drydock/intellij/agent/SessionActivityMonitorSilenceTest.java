package app.drydock.intellij.agent;

import app.drydock.activity.SessionActivityWatcher;
import app.drydock.app.ApplicationStateStore;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.Repository;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.RepositorySettings;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SessionWorkspace;
import app.drydock.agent.api.AgentKind;
import app.drydock.state.JsonApplicationStateRepository;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The activity monitor's silence watch: a live session of a reporter-backed
 * kind that produces no activity state for {@link
 * SessionActivityMonitor#SILENCE_WARN_AFTER} is named once at WARNING — the
 * defect that once left escalations waiting forever while the agent sat
 * idle at its prompt. A kind without a reporter is never silent-defective.
 */
class SessionActivityMonitorSilenceTest {

    @TempDir
    Path base;

    private final RepositoryId repositoryId = RepositoryId.newId();
    private final ManagedSessionId watched = ManagedSessionId.newId();
    private final ManagedSessionId codex = ManagedSessionId.newId();
    private ApplicationStateStore store;
    private ExecutorService executor;
    private Path activityDir;
    private final AtomicLong nanos = new AtomicLong(0);
    private final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private Handler capture;
    private Level previousLevel;

    @BeforeEach
    void setUp() {
        store = ApplicationStateStore.forRepository(new JsonApplicationStateRepository(base.resolve("state.json")));
        Repository repository = new Repository(repositoryId, base, "repo", Instant.parse("2026-08-12T10:00:00Z"),
                Instant.parse("2026-08-12T10:00:00Z"), RepositorySettings.DEFAULT);
        store.update(state -> state.withRepositories(List.of(repository))
                .withSessions(List.of(row(watched, "watched", AgentKind.PI), row(codex, "codex", AgentKind.CODEX))));
        activityDir = base.resolve("activity");
        executor = Executors.newSingleThreadExecutor();

        Logger logger = Logger.getLogger(SessionActivityMonitor.class.getName());
        capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    logged.add(record);
                }
            }

            @Override
            public void flush() { }

            @Override
            public void close() { }
        };
        previousLevel = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
    }

    @AfterEach
    void tearDown() {
        Logger logger = Logger.getLogger(SessionActivityMonitor.class.getName());
        logger.removeHandler(capture);
        logger.setLevel(previousLevel);
        executor.shutdownNow();
        store.flush();
    }

    private ManagedAgentSession row(ManagedSessionId id, String name, AgentKind kind) {
        return new ManagedAgentSession.Builder(id, repositoryId, name,
                new app.drydock.domain.AgentBinding(kind, Optional.of("conv-" + name), Optional.empty()),
                SessionWorkspace.inRepository(base), Instant.parse("2026-11-18T10:00:00Z"))
                .build()
                .withStatus(SessionStatus.RUNNING);
    }

    /** The agent reported its state: the state word the extension would have written. */
    private void report(String agentSessionId, String stateWord) throws Exception {
        Files.createDirectories(activityDir);
        Files.writeString(activityDir.resolve(agentSessionId), stateWord, StandardCharsets.UTF_8);
    }

    private SessionActivityMonitor monitor() {
        Function<Long, CompletableFuture<Void>> immediate = millis -> CompletableFuture.completedFuture(null);
        return new SessionActivityMonitor(() -> store,
                () -> new SessionActivityWatcher(activityDir, executor), executor, 1, immediate,
                session -> session.agentKind() == AgentKind.PI, nanos::get);
    }

    @Test
    void aSilentReporterBackedSessionIsWarnedAboutOncePerEpisode() throws Exception {
        SessionActivityMonitor monitor = monitor();
        try {
            tick(monitor);
            assertEquals(0, count("has reported no activity"), "silence under the threshold says nothing yet");

            nanos.addAndGet(SessionActivityMonitor.SILENCE_WARN_AFTER.toNanos());
            tick(monitor);
            assertEquals(1, count("has reported no activity"), "the silence is named once");

            tick(monitor);
            assertEquals(1, count("has reported no activity"), "one warning per episode, not per tick");
        } finally {
            monitor.dispose();
        }
    }

    @Test
    void aReportEndsTheSilenceAndANewEpisodeCanWarnAgain() throws Exception {
        SessionActivityMonitor monitor = monitor();
        try {
            tick(monitor);
            assertEquals(0, count("has reported no activity"), "the episode starts, it does not warn yet");

            nanos.addAndGet(SessionActivityMonitor.SILENCE_WARN_AFTER.toNanos());
            tick(monitor);
            assertEquals(1, count("has reported no activity"));

            report("conv-watched", "idle");
            tick(monitor);
            assertEquals(1, count("has reported no activity"), "a report ends the episode quietly");

            Files.delete(activityDir.resolve("conv-watched"));
            tick(monitor);
            assertEquals(1, count("has reported no activity"), "the fresh silence starts a new episode");

            nanos.addAndGet(SessionActivityMonitor.SILENCE_WARN_AFTER.toNanos());
            tick(monitor);
            assertEquals(2, count("has reported no activity"), "a fresh silence is a fresh episode");
        } finally {
            monitor.dispose();
        }
    }

    @Test
    void aReporterlessKindIsNeverNamedAsSilent() throws Exception {
        SessionActivityMonitor monitor = monitor();
        try {
            tick(monitor);
            nanos.addAndGet(Duration.ofHours(1).toNanos());
            tick(monitor);

            assertTrue(logged.stream().noneMatch(record -> record.getMessage().contains(String.valueOf(codex))),
                    "Codex never reports; its silence is by design, not a defect");
            assertEquals(1, count("has reported no activity"));
        } finally {
            monitor.dispose();
        }
    }

    private void tick(SessionActivityMonitor monitor) throws Exception {
        monitor.tickForTest().get(5, TimeUnit.SECONDS);
    }

    private long count(String fragment) {
        return logged.stream().filter(record -> record.getMessage().contains(fragment)).count();
    }
}
