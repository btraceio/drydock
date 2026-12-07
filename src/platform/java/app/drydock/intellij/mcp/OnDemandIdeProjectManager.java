package app.drydock.intellij.mcp;

import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryCatalog;
import app.drydock.mcp.IdeProjectOpenerDelegate;
import app.drydock.mcp.McpToolException;

import com.intellij.ide.impl.OpenProjectTask;
import com.intellij.ide.impl.ProjectUtil;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.wm.IdeFocusManager;
import com.intellij.openapi.wm.IdeFrame;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Opens a session's local worktree as an ephemeral IntelliJ project on demand
 * when {@code ide_open_project} is invoked, restores focus to the previous
 * window, and closes it automatically on Session Done or after an idle TTL.
 *
 * <p>Only projects opened by this manager are eligible for auto-close: a
 * project the user already had open is never tracked, and an ephemeral project
 * in which the user opens an editor tab is promoted to user-owned and left
 * alone. Ephemeral projects are never added to {@code drydock.openTaskWindows}
 * so they do not reopen across IDE restarts.</p>
 */
public final class OnDemandIdeProjectManager implements IdeProjectOpenerDelegate, AutoCloseable {

    private static final Logger LOG = System.getLogger(OnDemandIdeProjectManager.class.getName());

    /** Default idle timeout before an ephemeral project with no open editors is closed. */
    public static final Duration DEFAULT_IDLE_TTL = Duration.ofMinutes(20);

    /** Sweep cadence for the idle-TTL timer. */
    private static final Duration SWEEP_INTERVAL = Duration.ofMinutes(1);

    /** Bounded wait for opening a project on the EDT. */
    private static final Duration OPEN_TIMEOUT = Duration.ofSeconds(60);

    /** Bounded wait for cheap EDT probes (focused frame, open editors). */
    private static final Duration EDT_PROBE_TIMEOUT = Duration.ofSeconds(5);

    /** Handle for an open IDE project; production wraps {@link Project}, tests use fakes. */
    interface OpenProject {
        Path canonicalBasePath();
    }

    /** IDE seam; production talks to IntelliJ Platform, tests inject deterministic fakes. */
    interface Environment {
        List<OpenProject> openProjects();

        Optional<OpenProject> focusedProject();

        Optional<OpenProject> openProjectEphemerally(Path worktree, Optional<OpenProject> restoreFocusTo);

        boolean hasOpenEditors(OpenProject project);

        void closeProject(OpenProject project);

        boolean isDirectory(Path path);
    }

    private static final class Entry {
        volatile Instant lastUsedAt;
        final Set<ManagedSessionId> sessions = ConcurrentHashMap.newKeySet();

        Entry(Instant now, ManagedSessionId firstSession) {
            this.lastUsedAt = now;
            this.sessions.add(firstSession);
        }
    }

    private final Supplier<List<ManagedAgentSession>> sessions;
    private final Environment environment;
    private final Clock clock;
    private final Duration idleTtl;
    private final ConcurrentHashMap<Path, Entry> ephemeralProjects = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Path, CompletableFuture<Outcome>> inFlight = new ConcurrentHashMap<>();
    private final ScheduledExecutorService sweeper;

    public OnDemandIdeProjectManager(Supplier<List<ManagedAgentSession>> sessions) {
        this(sessions, new IdeEnvironment(), Clock.systemUTC(), DEFAULT_IDLE_TTL, true);
    }

    OnDemandIdeProjectManager(Supplier<List<ManagedAgentSession>> sessions, Environment environment,
                              Clock clock, Duration idleTtl, boolean startSweeper) {
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.environment = Objects.requireNonNull(environment, "environment");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.idleTtl = Objects.requireNonNull(idleTtl, "idleTtl");
        if (startSweeper) {
            this.sweeper = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "drydock-ide-project-ttl");
                thread.setDaemon(true);
                return thread;
            });
            this.sweeper.scheduleWithFixedDelay(this::sweepIdleQuietly,
                    SWEEP_INTERVAL.toMillis(), SWEEP_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
        } else {
            this.sweeper = null;
        }
    }

    @Override
    public Outcome openForSession(ManagedSessionId caller) throws McpToolException {
        ManagedAgentSession session = sessions.get().stream()
                .filter(candidate -> candidate.id().equals(caller))
                .findFirst()
                .orElseThrow(() -> new McpToolException("Session not found: " + caller));
        if (session.workspaceBox().isPresent()) {
            throw new McpToolException(
                    "This session runs on a remote workspace box; its worktree cannot be opened locally in IntelliJ.");
        }
        Path worktree = canonicalize(session.workingDirectory());
        if (!environment.isDirectory(worktree)) {
            throw new McpToolException("The session's worktree directory does not exist: " + worktree);
        }

        Optional<OpenProject> existing = findOpen(worktree);
        if (existing.isPresent()) {
            Entry tracked = ephemeralProjects.get(worktree);
            if (tracked != null) {
                tracked.lastUsedAt = clock.instant();
                tracked.sessions.add(caller);
            }
            return new Outcome(false, true, worktree.toString(),
                    "Worktree is already open as a project in IntelliJ.");
        }

        // Deduplicate concurrent open requests for the same worktree so parallel
        // ide_* retries do not race ProjectUtil.openOrImport twice.
        CompletableFuture<Outcome> mine = new CompletableFuture<>();
        CompletableFuture<Outcome> active = inFlight.putIfAbsent(worktree, mine);
        if (active != null) {
            return awaitInFlight(active, worktree);
        }
        try {
            Outcome outcome = openNow(worktree, caller);
            mine.complete(outcome);
            return outcome;
        } catch (McpToolException e) {
            mine.completeExceptionally(e);
            throw e;
        } catch (RuntimeException e) {
            McpToolException wrapped = new McpToolException(
                    "Could not open worktree in IntelliJ: " + e.getMessage());
            mine.completeExceptionally(wrapped);
            throw wrapped;
        } finally {
            inFlight.remove(worktree, mine);
        }
    }

    private Outcome openNow(Path worktree, ManagedSessionId caller) throws McpToolException {
        Optional<OpenProject> existing = findOpen(worktree);
        if (existing.isPresent()) {
            Entry tracked = ephemeralProjects.get(worktree);
            if (tracked != null) {
                tracked.lastUsedAt = clock.instant();
                tracked.sessions.add(caller);
            }
            return new Outcome(false, true, worktree.toString(),
                    "Worktree is already open as a project in IntelliJ.");
        }
        Optional<OpenProject> previousFocus = environment.focusedProject();
        Optional<OpenProject> opened = environment.openProjectEphemerally(worktree, previousFocus);
        if (opened.isEmpty()) {
            throw new McpToolException("IntelliJ did not open the worktree as a project: " + worktree);
        }
        Instant now = clock.instant();
        ephemeralProjects.compute(worktree, (path, current) -> {
            if (current == null) {
                return new Entry(now, caller);
            }
            current.lastUsedAt = now;
            current.sessions.add(caller);
            return current;
        });
        return new Outcome(true, false, worktree.toString(),
                "Opened worktree as an ephemeral IntelliJ project.");
    }

    private static Outcome awaitInFlight(CompletableFuture<Outcome> future, Path worktree) throws McpToolException {
        try {
            return future.get(OPEN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpToolException("Interrupted while waiting for IntelliJ to open " + worktree);
        } catch (TimeoutException e) {
            throw new McpToolException("Timed out waiting for IntelliJ to open " + worktree);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof McpToolException mcp) {
                throw mcp;
            }
            throw new McpToolException("Could not open worktree in IntelliJ: "
                    + (e.getCause() == null ? e.getMessage() : e.getCause().getMessage()));
        }
    }

    /**
     * Called when a session finishes via "Done with this task…" (single or bulk).
     * Closes the worktree's project only if this manager opened it ephemerally,
     * no other live session uses the same worktree, and the user has not opened
     * any editor tabs in it.
     */
    public void sessionDone(ManagedSessionId sessionId, Path worktree) {
        if (worktree == null) {
            return;
        }
        Path canonical = canonicalize(worktree);
        Entry entry = ephemeralProjects.get(canonical);
        if (entry == null) {
            return;
        }
        entry.sessions.remove(sessionId);
        boolean otherLiveSessionUsesWorktree = sessions.get().stream()
                .filter(other -> !other.id().equals(sessionId))
                .filter(other -> other.workspaceBox().isEmpty())
                .anyMatch(other -> canonicalize(other.workingDirectory()).equals(canonical));
        if (otherLiveSessionUsesWorktree) {
            return;
        }
        tryCloseEphemeral(canonical, entry);
    }

    /** Closes ephemeral projects that have been idle past {@link #idleTtl} with no open editors. */
    void sweepIdle() {
        Instant now = clock.instant();
        for (var pair : ephemeralProjects.entrySet()) {
            Path worktree = pair.getKey();
            Entry entry = pair.getValue();
            Optional<OpenProject> open = findOpen(worktree);
            if (open.isEmpty()) {
                ephemeralProjects.remove(worktree, entry);
                continue;
            }
            if (Duration.between(entry.lastUsedAt, now).compareTo(idleTtl) >= 0) {
                tryCloseEphemeral(worktree, entry);
            }
        }
    }

    private void sweepIdleQuietly() {
        try {
            sweepIdle();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Idle sweep for on-demand IDE projects failed", e);
        }
    }

    private void tryCloseEphemeral(Path worktree, Entry expected) {
        Optional<OpenProject> open = findOpen(worktree);
        if (open.isEmpty()) {
            ephemeralProjects.remove(worktree, expected);
            return;
        }
        if (environment.hasOpenEditors(open.get())) {
            // The user opened files in this project: promote to user-owned and never auto-close.
            ephemeralProjects.remove(worktree, expected);
            return;
        }
        if (ephemeralProjects.remove(worktree, expected)) {
            environment.closeProject(open.get());
        }
    }

    /** Visible for tests: whether {@code worktree} is currently tracked as ephemeral. */
    boolean isTrackedEphemeral(Path worktree) {
        return ephemeralProjects.containsKey(canonicalize(worktree));
    }

    private Optional<OpenProject> findOpen(Path canonicalWorktree) {
        return environment.openProjects().stream()
                .filter(project -> project.canonicalBasePath().equals(canonicalWorktree))
                .findFirst();
    }

    private static Path canonicalize(Path path) {
        return RepositoryCatalog.canonicalize(path);
    }

    @Override
    public void close() {
        if (sweeper != null) {
            sweeper.shutdownNow();
        }
        ephemeralProjects.clear();
    }

    private record IdeOpenProject(Project project, Path canonicalBasePath) implements OpenProject {
    }

    /** Production IDE wiring: EDT hops stay bounded and never save to {@code drydock.openTaskWindows}. */
    private static final class IdeEnvironment implements Environment {

        @Override
        public List<OpenProject> openProjects() {
            return Arrays.stream(ProjectManager.getInstance().getOpenProjects())
                    .filter(project -> !project.isDisposed() && project.getBasePath() != null)
                    .map(project -> (OpenProject) new IdeOpenProject(project,
                            canonicalize(Path.of(project.getBasePath()))))
                    .toList();
        }

        @Override
        public Optional<OpenProject> focusedProject() {
            CompletableFuture<Optional<OpenProject>> result = new CompletableFuture<>();
            ApplicationManager.getApplication().invokeLater(() -> {
                try {
                    IdeFrame frame = IdeFocusManager.getGlobalInstance().getLastFocusedFrame();
                    Project project = frame == null ? null : frame.getProject();
                    if (project != null && !project.isDisposed() && project.getBasePath() != null) {
                        result.complete(Optional.of(new IdeOpenProject(project,
                                canonicalize(Path.of(project.getBasePath())))));
                    } else {
                        result.complete(Optional.empty());
                    }
                } catch (RuntimeException e) {
                    result.complete(Optional.empty());
                }
            }, ModalityState.any());
            try {
                return result.get(EDT_PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (ExecutionException | TimeoutException e) {
                return Optional.empty();
            }
        }

        @Override
        public Optional<OpenProject> openProjectEphemerally(Path worktree, Optional<OpenProject> restoreFocusTo) {
            CompletableFuture<Optional<OpenProject>> result = new CompletableFuture<>();
            ApplicationManager.getApplication().invokeLater(() -> {
                try {
                    // Deliberately omits TaskWindows.remember(worktree) so ephemeral projects
                    // do not resurrect on the next IDE restart.
                    Project opened = ProjectUtil.openOrImport(worktree,
                            OpenProjectTask.build().withForceOpenInNewFrame(true));
                    if (opened == null || opened.isDisposed()) {
                        result.complete(Optional.empty());
                        return;
                    }
                    restoreFocus(restoreFocusTo, opened);
                    Path base = opened.getBasePath() == null ? worktree : canonicalize(Path.of(opened.getBasePath()));
                    result.complete(Optional.of(new IdeOpenProject(opened, base)));
                } catch (RuntimeException e) {
                    result.completeExceptionally(e);
                }
            }, ModalityState.nonModal());
            try {
                return result.get(OPEN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (TimeoutException e) {
                LOG.log(Level.WARNING, () -> "Timed out opening ephemeral IntelliJ project for " + worktree);
                return Optional.empty();
            } catch (ExecutionException e) {
                LOG.log(Level.WARNING, "Failed to open ephemeral IntelliJ project for " + worktree, e.getCause());
                return Optional.empty();
            }
        }

        private static void restoreFocus(Optional<OpenProject> previous, Project newlyOpened) {
            if (previous.isEmpty() || !(previous.get() instanceof IdeOpenProject prev)) {
                return;
            }
            Project target = prev.project();
            if (target.isDisposed() || target == newlyOpened) {
                return;
            }
            // Schedule on the next EDT turn so focus returns after the newly created
            // frame finishes activating.
            ApplicationManager.getApplication().invokeLater(() -> {
                if (!target.isDisposed()) {
                    ProjectUtil.focusProjectWindow(target, true);
                }
            }, ModalityState.nonModal(), target.getDisposed());
        }

        @Override
        public boolean hasOpenEditors(OpenProject openProject) {
            if (!(openProject instanceof IdeOpenProject ide) || ide.project().isDisposed()) {
                return false;
            }
            CompletableFuture<Boolean> result = new CompletableFuture<>();
            ApplicationManager.getApplication().invokeLater(() -> {
                try {
                    Project project = ide.project();
                    if (project.isDisposed()) {
                        result.complete(false);
                    } else {
                        result.complete(FileEditorManager.getInstance(project).getOpenFiles().length > 0);
                    }
                } catch (RuntimeException e) {
                    // Fail safe: if we cannot check open editors, assume true so we never
                    // close a window out from under the user.
                    result.complete(true);
                }
            }, ModalityState.any());
            try {
                return result.get(EDT_PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return true;
            } catch (ExecutionException | TimeoutException e) {
                return true;
            }
        }

        @Override
        public void closeProject(OpenProject openProject) {
            if (!(openProject instanceof IdeOpenProject ide)) {
                return;
            }
            Project project = ide.project();
            ApplicationManager.getApplication().invokeLater(() -> {
                if (!project.isDisposed()
                        && FileEditorManager.getInstance(project).getOpenFiles().length == 0) {
                    ProjectManager.getInstance().closeAndDispose(project);
                }
            }, ModalityState.nonModal(), project.getDisposed());
        }

        @Override
        public boolean isDirectory(Path path) {
            return Files.isDirectory(path);
        }
    }
}
