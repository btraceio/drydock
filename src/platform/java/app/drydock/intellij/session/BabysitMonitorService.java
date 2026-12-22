package app.drydock.intellij.session;

import app.drydock.app.ApplicationStateStore;
import app.drydock.babysit.BabysitDelta;
import app.drydock.babysit.BabysitEscalationNote;
import app.drydock.babysit.BabysitEvent;
import app.drydock.babysit.BabysitInstructions;
import app.drydock.babysit.BabysitLocks;
import app.drydock.babysit.BabysitMonitorRules;
import app.drydock.babysit.BabysitMonitorRules.Observation;
import app.drydock.babysit.BabysitMonitorRules.Step;
import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitProblem;
import app.drydock.babysit.BabysitState;
import app.drydock.babysit.BabysitStateTransforms;
import app.drydock.babysit.BabysitWakePolicy;
import app.drydock.babysit.BabysitWriteGuard.Verdict;
import app.drydock.babysit.Escalation;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.Repository;
import app.drydock.domain.SessionActivity;
import app.drydock.git.PrMonitorRead;
import app.drydock.git.PrMonitorRead.PrSnapshot;
import app.drydock.git.PrMonitorRead.PrSnapshot.Snapshot;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.DrydockSessionsListener;
import app.drydock.intellij.agent.AgentCloseConfirmation;
import app.drydock.intellij.agent.AgentExecution;
import app.drydock.intellij.agent.AgentExecutionRegistry;
import app.drydock.intellij.session.BabysitWaker.WakeOutcome;
import app.drydock.intellij.startup.DrydockStartupActivity;
import app.drydock.intellij.tasks.SessionPullRequestLookup;
import app.drydock.projects.SharedProject;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The babysitting monitor: polls the pull request of every active
 * engagement and wakes its babysitter with a delta file when something
 * changed. One per IDE, owned and disposed by {@link DrydockPluginService}.
 *
 * <p><b>Scheduling.</b> One daemon thread ({@code drydock-babysit-monitor})
 * runs one tick at a time; the next tick is scheduled from the END of the
 * previous one, so ticks never overlap however long a read, a fetch or a
 * wake takes. Every tick body is caught whole, so no exception ends the
 * series. The blocking work (gh, git, the resume) runs on the plugin
 * executor through the seams; the tick thread only waits for it, bounded.
 * Ticks only read the state store and submit pure transforms; nothing here
 * runs on the EDT.</p>
 *
 * <p><b>Per engagement, per tick</b> (every pairing that is not {@link
 * BabysitState#STOPPED}):</p>
 * <ul>
 *   <li>A pairing whose babysitter or watched row is missing is skipped --
 *       a start reserves its pairing before the babysitter row exists, so a
 *       missing row mid-run is a start in flight, not a dangling pairing.
 *       Dangling pairings are ended once, by {@link #start()}.</li>
 *   <li>{@link PrSnapshot.Unsupported} (no gh) pauses the engagement: logged
 *       once, nothing else changes. {@link PrSnapshot.Failed} backs it off
 *       (30 s, doubling, 10 min cap; the 60 s tick is the floor) and keeps the
 *       last good snapshot: a failed read is never "no change" and never
 *       "PR gone".</li>
 *   <li>A {@link Snapshot} records its head as the pairing's {@link
 *       BabysitPairing#knownHead()} (a push by anyone), ends the engagement
 *       when the PR is merged or closed, and is otherwise diffed against the
 *       last one by {@link BabysitMonitorRules#observe}. The first snapshot
 *       of an engagement {@link #start()} restored is a silent baseline and
 *       wakes nobody; the first snapshot of one that started later is
 *       diffed against a clean baseline ({@link Observation#clean}), so a PR
 *       already conflicting or red at the start wakes its babysitter at
 *       once, and every fresh engagement's first read is delivered as a
 *       first-status delta ({@link BabysitEvent.Kind#FIRST_STATUS}) even
 *       when the PR is green: the babysitter orients itself instead of
 *       waiting for a delta that clean news may never produce. Events wait
 *       in an in-memory pending list
 *       ({@link BabysitMonitorRules#coalesce}) until delivered.</li>
 *   <li>Pending events are delivered through the write guard
 *       ({@link BabysitLifecycle#babysitterMayWrite}, known base =
 *       the head just read) -- a point-in-time liveness sample plus a
 *       remote-tip comparison that the delta's push lease enforces, not an
 *       exclusion of the watched session's local work or of its next turn.
 *       Wakes the plugin holds back ({@link #holdWakes}) are skipped first:
 *       <ul>
 *         <li>A babysitter whose detached headless run still holds its run
 *             lock ({@link BabysitLocks#runLockFile}) is not woken at all: the
 *             wake is skipped and the events wait.</li>
 *         <li>{@code Allowed}: an ACT delta is written, the pairing is marked
 *             ACTING (only from WATCHING) and the babysitter is woken; when the
 *             wake completes the mark goes back to WATCHING. A delivered wake
 *             clears the pending events; a skipped one keeps them for the next
 *             tick.</li>
 *         <li>{@code WatchedBusy}: nobody is woken; the events stay pending and
 *             the guard is asked again next tick (the babysitter waits, never
 *             races the watched session's in-flight turn).</li>
 *         <li>{@code HeadMoved}: a READ-ONLY delta is delivered once per batch of
 *             events, and the events stay pending: the next read records the
 *             new head and the guard can then allow the write.</li>
 *         <li>{@code GitFailed}: logged, backed off, events kept.</li>
 *       </ul></li>
 * </ul>
 *
 * <p><b>Escalations go back to the watched session.</b> An unresolved
 * escalation of a live engagement is handed to the session it was raised
 * for: its text is written to a note file ({@link BabysitEscalationNote})
 * and a one-line pointer is typed into the watched session's agent, but
 * only while that agent sits idle at its prompt -- the same rule a
 * babysitter's own wake obeys, since a paste mid-turn is garbled and a
 * paste into a permission prompt answers it. One deliberate widening: an
 * agent of a reporter-backed kind that reports NO activity at all is
 * treated as sitting at its prompt (a silent reporter means the reporter
 * is not working in that process, and waiting for a report that will never
 * come held escalations forever while the agent sat idle). A busy, waiting
 * at a prompt, starting or stopped watched agent leaves the escalation
 * waiting for the next tick; a suspended engagement's waits for its
 * resume. A delivered escalation is
 * marked resolved and its pairing returns from ESCALATED to WATCHING, which
 * clears the flag on every surface; a tick also returns an ESCALATED pairing
 * with no open escalation to WATCHING, so the mark never outlives them. The
 * pass runs at the top of every tick, before and independent of the PR
 * read (a failing gh must not hold an escalation back), right after the
 * escalation is raised ({@link #escalationRaised}), and on the human's Send
 * Now ({@link #sendEscalationsOf}); {@link #dismissEscalationsOf} resolves
 * without delivering. All of them serialise on one lock, so an escalation
 * is typed once.</p>
 *
 * <p><b>Ending an engagement</b> (merged or closed, or dangling at start)
 * sets the pairing STOPPED -- kept for the UI's history, inactive for every
 * gate -- publishes the change, stops the babysitter's agent best-effort (as
 * deleting the watched session does), forgets its in-memory track, and
 * deletes its delta and instructions files best-effort. The babysitter's row
 * is left alone, for the human to remove like any session.</p>
 *
 * <p><b>Ownership.</b> The production {@link PrMonitorRead} rides the plugin
 * executor it is given, so {@link #dispose()} closes nothing the plugin
 * still needs; dispose must run before the plugin's review backend closes and
 * its executor shuts down. A wake still in flight at dispose may complete
 * and revert its ACTING mark after the plugin's final state flush; the mark
 * then persists and {@link #start()} reverts it on the next run.</p>
 */
public final class BabysitMonitorService implements Disposable {

    private static final Logger LOG = System.getLogger(BabysitMonitorService.class.getName());

    static final long PERIOD_MS = 60_000;
    static final long FIRST_TICK_MS = 15_000;

    /** The waits a tick puts on the executor's work: a gh read is bounded to 15 s, a fetch to 2 min. */
    static final Duration READ_WAIT = Duration.ofSeconds(45);
    static final Duration GUARD_WAIT = Duration.ofMinutes(3);
    static final Duration WAKE_WAIT = Duration.ofMinutes(2);

    /** One gh read of a pull request. */
    @FunctionalInterface
    interface PrReader {
        CompletableFuture<PrSnapshot> read(Path root, Optional<String> repository, int prNumber);
    }

    /** The write guard for {@code pairing}; never fails. */
    @FunctionalInterface
    interface WriteGuard {
        CompletableFuture<Verdict> check(BabysitPairing pairing, String prBranch, String knownBase);
    }

    /** Wakes {@code pairing}'s babysitter with a one-line pointer; never fails. */
    @FunctionalInterface
    interface Waker {
        CompletableFuture<WakeOutcome> wake(BabysitPairing pairing, String pointer);
    }

    /** What handing an engagement's open escalations to its watched session came to. */
    public sealed interface EscalationHandoff {

        /** {@code count} escalations were typed into the watched session's agent as one pointer and resolved. */
        record Delivered(int count) implements EscalationHandoff {
        }

        /** The watched agent is not ready for a programmatic prompt (busy or waiting on a prompt, starting or
         * stopped, just woken); {@code reason} says which, for the human's Send Now answer. The escalations wait. */
        record Waiting(String reason) implements EscalationHandoff {
            public Waiting {
                Objects.requireNonNull(reason, "reason");
            }
        }

        /** Nothing is open for the session. */
        record Nothing() implements EscalationHandoff {
        }

        /** The note could not be written or the pointer could not be typed; the escalations stay open. */
        record Failed(String message) implements EscalationHandoff {
            public Failed {
                Objects.requireNonNull(message, "message");
            }
        }
    }

    /** What the monitor remembers of one engagement between ticks; confined to the tick thread. */
    private static final class Track {
        Observation observation;
        List<BabysitEvent> pending = List.of();
        boolean readOnlySent;
        boolean paused;
        boolean instructionsEnsured;
        /**
         * The busy verdict was logged once for this busy episode; a different
         * verdict, a changed pending batch or a delivery resets it.
         */
        boolean busyLogged;
        /**
         * The wake hold was logged once for this hold episode; a wake that is
         * not held, a changed pending batch or a delivery resets it.
         */
        boolean heldLogged;
        /**
         * The detached run lock's hold was logged once for this episode; a free
         * lock, a changed pending batch or a delivery resets it.
         */
        boolean runLogged;
        /** Restored at {@link #start()}: its first read is a silent baseline, not diffed against a clean one. */
        boolean silentBaseline;
        /** The failed-read streak's delay; a good read resets it. */
        long readBackoffMs;
        /** The failed-delivery (write check, wake) streak's delay; only a delivered wake resets it. */
        long deliveryBackoffMs;
        long retryAfterMs;

        /** A new or delivered batch earns its skip reasons a fresh log line. */
        void resetSkipLogs() {
            busyLogged = false;
            heldLogged = false;
            runLogged = false;
        }
    }

    private final Supplier<ApplicationStateStore> stateStore;
    private final Path baseDir;
    private final PrReader reader;
    private final Function<Path, Optional<String>> repositoryOf;
    private final WriteGuard guard;
    private final Waker waker;
    private final Waker watchedNotifier;
    private final Runnable publish;
    private final Consumer<BabysitPairing> forgetBabysitter;
    private final LongSupplier clock;
    private final long firstTickMs;
    private final long periodMs;
    private final long backoffInitialMs;
    private final AutoCloseable closeOnDispose;
    private final ScheduledExecutorService scheduler;
    private final Map<ManagedSessionId, Track> tracks = new HashMap<>();
    /** Live, non-persisted poll/delivery problems per active babysitter; read by UI rebuilds. */
    private final ConcurrentHashMap<ManagedSessionId, BabysitProblem> problems = new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean stopped;
    /** Babysitters whose wakes are held back ({@link #holdWakes}); none by default. */
    private volatile Predicate<ManagedSessionId> wakesHeld = id -> false;
    /** Serialises escalation hand-offs and dismissals: the tick's and the human's never both type one escalation. */
    private final ReentrantLock escalationLock = new ReentrantLock();
    /** The escalations whose failed hand-off was already logged; cleared as they are resolved. */
    private final Set<UUID> handoffFailureLogged = ConcurrentHashMap.newKeySet();
    /** The escalations whose waiting hand-off was already logged at INFO; cleared as they are resolved. */
    private final Set<UUID> handoffWaitingLogged = ConcurrentHashMap.newKeySet();

    /**
     * The full seam; {@code closeOnDispose} is closed by {@link #dispose()};
     * {@code forgetBabysitter} removes an ended engagement's babysitter
     * session wherever it is hosted -- agent and console with it, a no-op
     * when there is no row -- and must not block. {@code watchedNotifier}
     * types an escalation pointer into the pairing's WATCHED session, and
     * only into an agent idle at its prompt; never fails.
     */
    BabysitMonitorService(Supplier<ApplicationStateStore> stateStore, Path baseDir, PrReader reader,
                          Function<Path, Optional<String>> repositoryOf, WriteGuard guard, Waker waker,
                          Waker watchedNotifier, Runnable publish, Consumer<BabysitPairing> forgetBabysitter,
                          LongSupplier clock,
                          long firstTickMs, long periodMs, long backoffInitialMs, AutoCloseable closeOnDispose) {
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore");
        this.baseDir = Objects.requireNonNull(baseDir, "baseDir");
        this.reader = Objects.requireNonNull(reader, "reader");
        this.repositoryOf = Objects.requireNonNull(repositoryOf, "repositoryOf");
        this.guard = Objects.requireNonNull(guard, "guard");
        this.waker = Objects.requireNonNull(waker, "waker");
        this.watchedNotifier = Objects.requireNonNull(watchedNotifier, "watchedNotifier");
        this.publish = Objects.requireNonNull(publish, "publish");
        this.forgetBabysitter = Objects.requireNonNull(forgetBabysitter, "forgetBabysitter");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.firstTickMs = firstTickMs;
        this.periodMs = periodMs;
        this.backoffInitialMs = backoffInitialMs;
        this.closeOnDispose = closeOnDispose;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "drydock-babysit-monitor");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * The production monitor: gh reads through a {@link PrMonitorRead} on
     * {@code executor} (injected, so never shut down here), the GitHub
     * repository setting of the project registered for the repository's
     * root, and the write guard and the wake through the session service of
     * the project hosting the babysitter, else the watched session, else any
     * open project. One {@link BabysitWaker} serves every wake (its
     * per-babysitter serialisation and woken marks are per instance), made
     * on the first wake; nothing IDE-bound is touched until a tick needs it.
     * An ended engagement's babysitter session is removed through the
     * session service of the project hosting the babysitter, else the
     * watched session, else any open project; with no project at all its
     * agent is stopped through the application-wide execution registry and
     * the row is left for the next start.
     */
    public static BabysitMonitorService create(DrydockPluginService plugin, Path baseDir, ExecutorService executor,
                                               Supplier<List<SharedProject>> projects) {
        PrMonitorRead read = new PrMonitorRead(executor);
        AtomicReference<BabysitWaker> sharedWaker = new AtomicReference<>();
        AtomicReference<BabysitWaker> watchedWaker = new AtomicReference<>();
        return new BabysitMonitorService(plugin::stateStore, baseDir, read::read,
                root -> SessionPullRequestLookup.repositoryOf(root, projects.get()),
                (pairing, branch, base) -> sessionsFor(pairing)
                        .map(sessions -> sessions.babysitterMayWrite(pairing, branch, base))
                        .orElseGet(() -> CompletableFuture.completedFuture(new Verdict.GitFailed(
                                "No open project can check the pull request's branch"))),
                (pairing, pointer) -> sharedWaker.updateAndGet(existing -> existing != null ? existing
                                : BabysitWaker.of(plugin, AgentExecutionRegistry.getInstance(),
                                        BabysitMonitorService::sessionsFor))
                        .wake(pairing.babysitterId(), pointer),
                (pairing, pointer) -> watchedWaker.updateAndGet(existing -> existing != null ? existing
                                : BabysitWaker.forWatched(plugin, AgentExecutionRegistry.getInstance()))
                        .wake(pairing.watchedId(), pointer),
                DrydockSessionsListener::publishChanged,
                pairing -> {
                    Optional<DrydockSessionService> sessions = sessionsFor(pairing);
                    if (sessions.isEmpty()) {
                        LOG.log(Level.WARNING, "No open project can remove the ended babysitter "
                                + pairing.babysitterId() + "; its agent is stopped and its row stays");
                        AgentExecutionRegistry.getInstance().stop(pairing.babysitterId());
                        return;
                    }
                    sessions.get().deleteSession(pairing.babysitterId())
                            .handle((ignored, failure) -> {
                                if (failure != null) {
                                    LOG.log(Level.WARNING, "Could not remove the ended babysitter "
                                            + pairing.babysitterId() + ": " + failure);
                                }
                                return null;
                            });
                },
                System::currentTimeMillis,
                FIRST_TICK_MS, PERIOD_MS, BabysitMonitorRules.BACKOFF_INITIAL_MS, read);
    }

    private static Optional<DrydockSessionService> sessionsFor(BabysitPairing pairing) {
        AgentExecutionRegistry registry = AgentExecutionRegistry.getInstance();
        Optional<Project> host = hostOf(registry, pairing.babysitterId())
                .or(() -> hostOf(registry, pairing.watchedId()))
                .or(() -> Arrays.stream(ProjectManager.getInstance().getOpenProjects())
                        .filter(project -> !project.isDisposed() && !project.isDefault())
                        .findFirst());
        return host.map(DrydockStartupActivity::sessions);
    }

    private static Optional<Project> hostOf(AgentExecutionRegistry registry, ManagedSessionId id) {
        return registry.execution(id).flatMap(AgentExecution::host).filter(project -> !project.isDisposed());
    }

    /**
     * Restores the engagements -- synchronously, on the caller's thread,
     * before any start can reserve a pairing: a pairing whose babysitter or
     * watched row is missing (an IDE that died mid-start) is ended, an
     * ACTING mark left by an interrupted wake is reverted to WATCHING, and
     * every engagement kept is marked for a silent first baseline -- then
     * schedules the first tick. Idempotent; does nothing after {@link #dispose()}.
     */
    public void start() {
        if (stopped || !started.compareAndSet(false, true)) {
            return;
        }
        try {
            restore();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Restoring the babysitting engagements failed; monitoring starts anyway", e);
        }
        scheduleNext(firstTickMs);
    }

    /** Live poll/delivery problems of active engagements, keyed by babysitter session id. Any thread. */
    public Map<ManagedSessionId, BabysitProblem> problems() {
        return problems.isEmpty() ? Map.of() : Map.copyOf(problems);
    }

    /** The live poll/delivery problem of {@code babysitterId}, if any. Any thread. */
    public Optional<BabysitProblem> problemOf(ManagedSessionId babysitterId) {
        return Optional.ofNullable(problems.get(babysitterId));
    }

    private void recordProblem(ManagedSessionId babysitterId, BabysitProblem problem) {
        BabysitProblem previous = problems.put(babysitterId, problem);
        if (!problem.equals(previous)) {
            publish.run();
        }
    }

    private void clearProblem(ManagedSessionId babysitterId) {
        if (problems.remove(babysitterId) != null) {
            publish.run();
        }
    }

    /**
     * Holds back the wakes of every babysitter {@code held} answers true
     * for, until the next call: such a wake is skipped like a busy one and
     * its events wait. The detach/re-attach handshake's fail-closed gate --
     * while a re-attach has not confirmed that a detached watcher can no
     * longer run a babysitter's conversation, the IDE must not run it too.
     * Any thread.
     */
    public void holdWakes(Predicate<ManagedSessionId> held) {
        wakesHeld = Objects.requireNonNull(held, "held");
    }

    /**
     * The suspend cascade for {@code watchedId} whose agent just stopped, for
     * callers outside the plugin's own lifecycle (the session end recorder, a
     * session service without a monitor reference): resolves the running
     * monitor or answers silently when none runs (no IDE application, tests,
     * non-production backend, disposal). An IDE quit is excluded -- quit
     * deactivates every agent, and the detach handover, not suspension, is
     * what governs engagements at quit; a quit-time remote kill that somehow
     * reaches this cascade is excluded with them. Never throws: a failed
     * pause must not fail the caller's own settle.
     */
    public static void suspendEngagementsOfStopped(ManagedSessionId watchedId) {
        if (AgentCloseConfirmation.isQuitting()) {
            return;
        }
        BabysitMonitorService monitor = DrydockPluginService.babysitMonitorOrNull();
        if (monitor == null) {
            return;
        }
        try {
            monitor.suspendEngagementsOf(watchedId);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, () -> "Suspending the engagements of " + watchedId + " failed", e);
        }
    }

    /**
     * Pauses every engagement of {@code watchedId} because its agent is no
     * longer running: the pairings are marked {@link BabysitState#SUSPENDED}
     * and the babysitters' agents are stopped (best-effort, wherever they
     * run; their rows stay). The monitor then neither polls their pull
     * requests nor wakes them, and a detach hands them to no watcher. An IDE
     * quit must not call this: quit deactivates every agent, and the
     * detach handover -- not suspension -- is what governs engagements at
     * quit. No-op (and cheap) when nothing watches {@code watchedId}.
     */
    public void suspendEngagementsOf(ManagedSessionId watchedId) {
        if (stopped) {
            return;
        }
        AgentExecutionRegistry registry = AgentExecutionRegistry.getInstance();
        if (registry.isRunning(watchedId) || registry.isStarting(watchedId)
                || registry.launchClaims().isClaimed(watchedId)) {
            // The watched session's agent is live again (a stale end event
            // settled after a new start) or a launch holds it: pausing now
            // would stop the babysitter of a running engagement and strand
            // it SUSPENDED until the next start. A pause that is wrongly
            // skipped self-heals -- the monitor keeps watching and its next
            // wake resumes the babysitter.
            LOG.log(Level.DEBUG, () -> "Not suspending the engagements of " + watchedId
                    + ": its agent runs or is launching");
            return;
        }
        List<BabysitPairing> paused = BabysitStateTransforms.liveWatchedPairings(stateStore.get().state(),
                watchedId);
        if (paused.isEmpty()) {
            return;
        }
        AtomicBoolean changed = new AtomicBoolean();
        stateStore.get().update(state -> {
            ApplicationState updated = BabysitStateTransforms.withWatchedSuspended(state, watchedId);
            changed.set(updated != state);
            return updated;
        });
        if (!changed.get()) {
            // Raced another writer that suspended them first.
            return;
        }
        publish.run();
        for (BabysitPairing pairing : paused) {
            // The track is kept, not dropped: on resume the engagement
            // continues diffing from the observation frozen at suspension,
            // so the next read delivers only what changed while it was
            // paused -- no synthetic status wake on resume.
            clearProblem(pairing.babysitterId());
            stopBabysitter(pairing, registry);
            LOG.log(Level.INFO, "Babysitting PR #" + pairing.prNumber() + " of " + watchedId
                    + " is suspended: its watched session is deactivated");
        }
    }

    /**
     * Resumes every engagement {@code watchedId} suspended earlier: the
     * pairings return to {@link BabysitState#WATCHING} and the babysitters'
     * agents are resumed (background, no prompt, unconditional -- even one
     * the human had deactivated while the watched session was down), so the
     * engagement is fully live again without a click. A babysitter already
     * running or launching is left alone; one with no bound conversation is
     * skipped with a log (a resume without one is a picker). The monitor's
     * next read of each resumed engagement delivers whatever changed on its
     * pull request while it was paused. No-op when nothing of {@code
     * watchedId} is suspended.
     */
    public void resumeEngagementsOf(ManagedSessionId watchedId) {
        if (stopped) {
            return;
        }
        List<BabysitPairing> woken = BabysitStateTransforms.suspendedWatchedPairings(
                stateStore.get().state(), watchedId);
        if (woken.isEmpty()) {
            return;
        }
        AtomicBoolean changed = new AtomicBoolean();
        stateStore.get().update(state -> {
            ApplicationState updated = BabysitStateTransforms.withWatchedResumed(state, watchedId);
            changed.set(updated != state);
            return updated;
        });
        if (!changed.get()) {
            // Raced another writer that resumed them first.
            return;
        }
        publish.run();
        AgentExecutionRegistry registry = AgentExecutionRegistry.getInstance();
        for (BabysitPairing pairing : woken) {
            resumeBabysitter(pairing, registry);
            LOG.log(Level.INFO, "Babysitting PR #" + pairing.prNumber() + " of " + watchedId
                    + " is watching again: its watched session is active");
        }
    }

    /**
     * Stops {@code pairing}'s babysitter's agent wherever it runs, keeping
     * its row. A local agent that does not run is nothing to stop (and no
     * session service is resolved for it); anything running goes through a
     * hosting project's session service -- whose Stop is also what ends a
     * box-side agent. With no project to serve a box row, its agent keeps
     * running detached on the box and is reported as such -- the registry
     * fallback can only end a local agent. Fire-and-forget; a failed stop of
     * a local agent is logged, and the monitor skips waking a suspended
     * engagement either way.
     */
    private void stopBabysitter(BabysitPairing pairing, AgentExecutionRegistry registry) {
        ManagedSessionId babysitterId = pairing.babysitterId();
        ManagedAgentSession row = DrydockSessionService.findIn(stateStore.get().state(), babysitterId);
        if (row == null) {
            return;
        }
        if (row.workspaceBox().isEmpty() && !registry.isRunning(babysitterId)
                && !registry.isStarting(babysitterId)) {
            return;
        }
        Optional<DrydockSessionService> sessions = sessionsFor(pairing);
        if (sessions.isPresent()) {
            sessions.get().stopSession(babysitterId)
                    .handle((ignored, failure) -> {
                        if (failure != null) {
                            LOG.log(Level.WARNING, "Could not stop the suspended babysitter "
                                    + babysitterId + ": " + failure);
                        }
                        return null;
                    });
            return;
        }
        if (row.workspaceBox().isPresent()) {
            LOG.log(Level.WARNING, "No open project can stop the box-side agent of the suspended babysitter "
                    + babysitterId + "; it keeps running on the box while its engagement is suspended");
            return;
        }
        LOG.log(Level.WARNING, "No open project can stop the suspended babysitter " + babysitterId
                + "; its local agent is stopped and its row stays");
        registry.stop(babysitterId);
    }

    /**
     * Resumes {@code pairing}'s babysitter's agent in the background, no
     * prompt: skipped when it already runs, is launching, has no bound
     * conversation (an unbound resume is a picker, never an automation), or
     * when no open project can serve the resume. Fire-and-forget; a failure
     * is logged and the next watched activation retries.
     */
    private void resumeBabysitter(BabysitPairing pairing, AgentExecutionRegistry registry) {
        ManagedSessionId babysitterId = pairing.babysitterId();
        if (registry.isRunning(babysitterId) || registry.isStarting(babysitterId)
                || registry.launchClaims().isClaimed(babysitterId)) {
            return;
        }
        ManagedAgentSession row = DrydockSessionService.findIn(stateStore.get().state(), babysitterId);
        if (row == null || row.agentSessionId().isEmpty()) {
            LOG.log(Level.INFO, "Babysitter " + babysitterId + " has no bound conversation; it is not"
                    + " resumed automatically (a resume without one is a picker)");
            return;
        }
        Optional<DrydockSessionService> sessions = sessionsFor(pairing);
        if (sessions.isEmpty()) {
            LOG.log(Level.WARNING, "No open project can resume the babysitter " + babysitterId
                    + " of the reactivated session " + pairing.watchedId() + "; it stays stopped");
            return;
        }
        sessions.get().resumeSession(babysitterId)
                .handle((ignored, failure) -> {
                    if (failure != null) {
                        LOG.log(Level.WARNING, "Could not resume the babysitter " + babysitterId
                                + " of the reactivated session " + pairing.watchedId() + ": " + failure);
                    }
                    return null;
                });
    }

    @Override
    public void dispose() {
        stopped = true;
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.log(Level.WARNING, "The babysitting monitor's tick did not stop within 5 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (closeOnDispose != null) {
            try {
                closeOnDispose.close();
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Closing the babysitting monitor's reader failed", e);
            }
        }
    }

    private void scheduleNext(long delayMs) {
        if (stopped) {
            return;
        }
        try {
            scheduler.schedule(this::loop, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            LOG.log(Level.DEBUG, "The babysitting monitor is shut down; no further ticks");
        }
    }

    private void loop() {
        try {
            tick();
        } catch (RuntimeException | Error e) {
            LOG.log(Level.WARNING, "A babysitting monitor tick failed; the next one runs on schedule", e);
        } finally {
            scheduleNext(periodMs);
        }
    }

    void restore() {
        ApplicationStateStore store = stateStore.get();
        ApplicationState state = store.state();
        for (BabysitPairing pairing : state.pairings()) {
            if (pairing.state() == BabysitState.STOPPED) {
                continue;
            }
            if (!hasRow(state, pairing.babysitterId()) || !hasRow(state, pairing.watchedId())) {
                end(store, pairing, "a session of the engagement no longer exists");
                continue;
            }
            if (pairing.state() == BabysitState.ACTING) {
                setStateIf(store, pairing, BabysitState.ACTING, BabysitState.WATCHING);
            }
            // What a restored engagement's PR shows now predates this run:
            // its first read is a silent baseline. A restored SUSPENDED
            // engagement (its watched session is idle and stays so until the
            // human resumes it) gets one too, so resuming it later never
            // wakes its babysitter with a status dump of a PR nothing has
            // changed on since before the restart.
            tracks.computeIfAbsent(pairing.babysitterId(), id -> new Track()).silentBaseline = true;
        }
    }

    /** One pass over the active engagements. Package-private: tests drive ticks directly. */
    void tick() {
        if (stopped) {
            return;
        }
        ApplicationStateStore store = stateStore.get();
        ApplicationState state = store.state();
        Set<ManagedSessionId> active = new HashSet<>();
        for (BabysitPairing pairing : state.pairings()) {
            if (pairing.state() != BabysitState.STOPPED) {
                active.add(pairing.babysitterId());
            }
        }
        tracks.keySet().retainAll(active);
        if (problems.keySet().retainAll(active)) {
            publish.run();
        }
        if (BabysitStateTransforms.withSettledEscalatedWatching(state) != state) {
            // An escalated mark with no open escalation left behind it: the
            // flag must not outlive what it stood for. Decided again inside
            // the update, against the state as it is then.
            store.update(BabysitStateTransforms::withSettledEscalatedWatching);
            publish.run();
        }
        for (BabysitPairing pairing : state.pairings()) {
            if (stopped || Thread.currentThread().isInterrupted()) {
                return;
            }
            if (pairing.state() == BabysitState.STOPPED || pairing.state() == BabysitState.SUSPENDED) {
                continue;
            }
            try {
                handOffEscalations(pairing);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Handing the escalations of PR #" + pairing.prNumber() + " to "
                        + pairing.watchedId() + " failed this tick", e);
            }
            try {
                tickOne(store, state, pairing);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Monitoring PR #" + pairing.prNumber() + " of " + pairing.watchedId()
                        + " failed this tick", e);
            }
        }
    }

    /**
     * Hands the open escalations of {@code watchedId}'s live engagements to
     * it right away instead of at the next tick: the babysitter just raised
     * one. Dispatched to the tick thread, so the caller (an MCP handler)
     * never waits for the delivery. Any thread.
     */
    public void escalationRaised(ManagedSessionId watchedId) {
        Objects.requireNonNull(watchedId, "watchedId");
        if (stopped) {
            return;
        }
        try {
            scheduler.execute(() -> {
                try {
                    sendEscalationsOf(watchedId);
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "Handing a fresh escalation to " + watchedId + " failed; the next"
                            + " tick retries", e);
                }
            });
        } catch (RejectedExecutionException e) {
            LOG.log(Level.DEBUG, "The babysitting monitor is shut down; the escalation waits for the next start");
        }
    }

    /**
     * {@link #escalationRaised} for callers without a monitor reference (the
     * MCP tool context): silent when no monitor runs. Never throws.
     */
    public static void escalationRaisedFor(ManagedSessionId watchedId) {
        BabysitMonitorService monitor = DrydockPluginService.babysitMonitorOrNull();
        if (monitor != null) {
            monitor.escalationRaised(watchedId);
        }
    }

    /**
     * Hands every open escalation of {@code watchedId}'s live engagements to
     * its agent now -- the human's Send Now, and the fresh-escalation path.
     * Answers the first outcome that is not {@link
     * EscalationHandoff.Nothing} (a session is normally watched by one
     * engagement). Blocks for the note write and the PTY write (bounded by
     * {@link #WAKE_WAIT}): never on the EDT.
     */
    public EscalationHandoff sendEscalationsOf(ManagedSessionId watchedId) {
        Objects.requireNonNull(watchedId, "watchedId");
        EscalationHandoff answer = new EscalationHandoff.Nothing();
        if (stopped) {
            return answer;
        }
        for (BabysitPairing pairing : stateStore.get().state().pairings()) {
            if (!pairing.watchedId().equals(watchedId) || pairing.state() == BabysitState.STOPPED) {
                continue;
            }
            EscalationHandoff outcome = handOffEscalations(pairing);
            if (answer instanceof EscalationHandoff.Nothing) {
                answer = outcome;
            }
        }
        return answer;
    }

    /**
     * Resolves every open escalation of {@code watchedId}'s engagements
     * without delivering it -- the human read it and wants it gone -- and
     * answers how many. One state update; never on the EDT.
     */
    public int dismissEscalationsOf(ManagedSessionId watchedId) {
        Objects.requireNonNull(watchedId, "watchedId");
        escalationLock.lock();
        try {
            ApplicationStateStore store = stateStore.get();
            List<UUID> ids = new ArrayList<>();
            for (BabysitPairing pairing : store.state().pairings()) {
                if (pairing.watchedId().equals(watchedId)) {
                    BabysitStateTransforms.openEscalationsOf(store.state(), pairing)
                            .forEach(escalation -> ids.add(escalation.id()));
                }
            }
            if (ids.isEmpty()) {
                return 0;
            }
            resolve(store, ids);
            LOG.log(Level.INFO, ids.size() + " escalation(s) for " + watchedId + " were dismissed undelivered");
            return ids.size();
        } finally {
            escalationLock.unlock();
        }
    }

    /**
     * One hand-off of {@code pairing}'s open escalations to its watched
     * session: every one of them in a single note, one pointer typed, all
     * resolved when it was delivered. The state is read again under the
     * lock, so what a concurrent hand-off or dismissal already settled is
     * not typed twice.
     */
    private EscalationHandoff handOffEscalations(BabysitPairing pairing) {
        if (BabysitStateTransforms.openEscalationsOf(stateStore.get().state(), pairing).isEmpty()) {
            return new EscalationHandoff.Nothing();
        }
        escalationLock.lock();
        try {
            ApplicationStateStore store = stateStore.get();
            ApplicationState state = store.state();
            Optional<BabysitPairing> live = state.pairings().stream()
                    .filter(found -> found.babysitterId().equals(pairing.babysitterId())
                            && found.watchedId().equals(pairing.watchedId())
                            && found.prNumber() == pairing.prNumber()
                            && found.state() != BabysitState.STOPPED)
                    .findFirst();
            List<Escalation> open = live.map(found -> BabysitStateTransforms.openEscalationsOf(state, found))
                    .orElse(List.of());
            if (open.isEmpty()) {
                return new EscalationHandoff.Nothing();
            }
            Escalation latest = open.get(open.size() - 1);
            if (live.get().state() == BabysitState.SUSPENDED) {
                // The watched agent is not running; the resume makes the pairing live again.
                return waiting(pairing, open, latest,
                        "its agent is not running (the engagement is suspended until the session is resumed)");
            }
            Path note = BabysitEscalationNote.fileFor(baseDir, pairing.watchedId(), pairing.prNumber(), latest.id());
            try {
                BabysitEscalationNote.write(note, BabysitEscalationNote.render(pairing.prNumber(), open));
            } catch (IOException e) {
                return handoffFailed(pairing, latest, "The escalation note " + note + " could not be written: " + e);
            }
            String pointer = BabysitEscalationNote.pointer(pairing.prNumber(), note);
            if (!BabysitWakePolicy.isWakePointer(pointer)) {
                return handoffFailed(pairing, latest, "The note path " + note + " cannot be a one-line prompt");
            }
            CompletableFuture<WakeOutcome> typed;
            try {
                typed = watchedNotifier.wake(live.get(), pointer);
            } catch (RuntimeException e) {
                typed = CompletableFuture.completedFuture(new WakeOutcome.Failed(Optional.empty(), String.valueOf(e)));
            }
            Optional<WakeOutcome> outcome = await(typed, WAKE_WAIT);
            if (delivered(outcome)) {
                resolve(store, open.stream().map(Escalation::id).toList());
                LOG.log(Level.INFO, "Babysitting PR #" + pairing.prNumber() + " of " + pairing.watchedId() + ": "
                        + open.size() + " escalation(s) handed to the watched session");
                return new EscalationHandoff.Delivered(open.size());
            }
            if (failed(outcome)) {
                return handoffFailed(pairing, latest, ((WakeOutcome.Failed) outcome.get()).message());
            }
            return waiting(pairing, open, latest,
                    waitingReason((WakeOutcome.Skipped) outcome.get()));
        } finally {
            escalationLock.unlock();
        }
    }

    /** A waiting hand-off: the escalations stay open and the reason is logged at INFO once per latest escalation. */
    private EscalationHandoff waiting(BabysitPairing pairing, List<Escalation> open, Escalation latest, String reason) {
        if (handoffWaitingLogged.add(latest.id())) {
            LOG.log(Level.INFO, "Babysitting PR #" + pairing.prNumber() + " of " + pairing.watchedId() + ": "
                    + open.size() + " escalation(s) wait for the watched agent (" + reason + "); the hand-off"
                    + " retries every tick, and the human's Send Now can force it");
        }
        return new EscalationHandoff.Waiting(reason);
    }

    /**
     * Why a skipped wake leaves the escalation waiting, from the skip reason
     * and the activity snapshot the decision read. Honest over precise: the
     * snapshot can be a moment old by the time the human reads it.
     */
    private static String waitingReason(WakeOutcome.Skipped skipped) {
        return switch (skipped.activity().orElse(SessionActivity.UNKNOWN)) {
            case BUSY -> "its agent reported it is busy";
            case NEEDS_ATTENTION -> "its agent is waiting for the human at a prompt";
            case IDLE, IDLE_ATTENTION -> "the previous hand-over has not been picked up yet";
            case UNKNOWN -> skipped.reason() == BabysitWakePolicy.Decision.SKIP_UNBOUND
                    ? "its agent is not running and no conversation is bound to resume"
                    : "its agent is not running, or it reports no activity and is of a kind that never does";
        };
    }

    /** Marks {@code ids} resolved (returning their pairings to WATCHING) and publishes the change. */
    private void resolve(ApplicationStateStore store, List<UUID> ids) {
        AtomicBoolean changed = new AtomicBoolean();
        store.update(state -> {
            ApplicationState updated = BabysitStateTransforms.withEscalationsResolved(state, ids);
            changed.set(updated != state);
            return updated;
        });
        handoffFailureLogged.removeAll(ids);
        handoffWaitingLogged.removeAll(ids);
        if (changed.get()) {
            publish.run();
        }
    }

    /** A failed hand-off, logged at WARNING once per latest escalation; every tick retries it. */
    private EscalationHandoff handoffFailed(BabysitPairing pairing, Escalation latest, String message) {
        if (handoffFailureLogged.add(latest.id())) {
            LOG.log(Level.WARNING, "The escalation for PR #" + pairing.prNumber() + " could not be handed to "
                    + pairing.watchedId() + " (" + message + "); retried every tick, and it stays on the session"
                    + " for the human");
        }
        return new EscalationHandoff.Failed(message);
    }

    private void tickOne(ApplicationStateStore store, ApplicationState state, BabysitPairing pairing) {
        if (!hasRow(state, pairing.babysitterId()) || !hasRow(state, pairing.watchedId())) {
            LOG.log(Level.DEBUG, () -> "Babysitter " + pairing.babysitterId() + " has no row yet; skipped");
            return;
        }
        Track track = tracks.computeIfAbsent(pairing.babysitterId(), id -> new Track());
        if (clock.getAsLong() < track.retryAfterMs) {
            return;
        }
        Optional<Path> root = state.repositories().stream()
                .filter(repository -> repository.id().equals(pairing.repositoryId()))
                .map(Repository::root)
                .findFirst();
        if (root.isEmpty()) {
            LOG.log(Level.WARNING, "The repository of babysat PR #" + pairing.prNumber() + " is no longer known");
            recordProblem(pairing.babysitterId(),
                    BabysitProblem.error("The pull request's repository is no longer known"));
            backOffRead(track);
            return;
        }
        Optional<String> repository;
        try {
            repository = repositoryOf.apply(root.get());
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Could not read the GitHub repository setting of " + root.get(), e);
            repository = Optional.empty();
        }
        PrSnapshot outcome = await(reader.read(root.get(), repository, pairing.prNumber()), READ_WAIT)
                .orElseGet(() -> new PrSnapshot.Failed("The pull request read did not complete"));
        switch (outcome) {
            case PrSnapshot.Unsupported unsupported -> {
                recordProblem(pairing.babysitterId(), BabysitProblem.paused("gh is unavailable"));
                if (!track.paused) {
                    LOG.log(Level.INFO, "gh is unavailable: babysitting PR #" + pairing.prNumber()
                            + " is paused until it is");
                    track.paused = true;
                }
            }
            case PrSnapshot.Failed failed -> {
                track.paused = false;
                recordProblem(pairing.babysitterId(), BabysitProblem.error(failed.message()));
                backOffRead(track);
                LOG.log(Level.INFO, "Reading babysat PR #" + pairing.prNumber() + " failed ("
                        + failed.message() + "); retry in " + track.readBackoffMs + " ms");
            }
            case Snapshot snapshot -> {
                track.paused = false;
                track.readBackoffMs = 0;
                track.retryAfterMs = 0;
                if (track.deliveryBackoffMs == 0) {
                    // A good read clears only a read problem: a delivery problem
                    // (deliveryBackoffMs > 0) stays until a delivery succeeds.
                    clearProblem(pairing.babysitterId());
                }
                observed(store, pairing, track, snapshot);
            }
        }
    }

    private void observed(ApplicationStateStore store, BabysitPairing pairing, Track track, Snapshot snapshot) {
        if (BabysitMonitorRules.ended(snapshot)) {
            end(store, pairing, "PR #" + pairing.prNumber() + " is " + snapshot.lifecycle());
            return;
        }
        if (!track.instructionsEnsured) {
            ensureInstructions(pairing, snapshot.headRefName());
            track.instructionsEnsured = true;
        }
        if (!pairing.knownHead().equals(Optional.of(snapshot.headRefOid()))) {
            store.update(state -> BabysitStateTransforms.withPairingHead(state, pairing.babysitterId(),
                    snapshot.headRefOid()));
        }
        BabysitPairing current = pairing.withKnownHead(snapshot.headRefOid());
        boolean firstRead = track.observation == null;
        if (firstRead && track.silentBaseline) {
            track.observation = Observation.first(snapshot);
            LOG.log(Level.INFO, "Babysitting PR #" + pairing.prNumber() + " of " + pairing.watchedId()
                    + ": first read after a restore is a silent baseline; it wakes on the next change");
            return;
        }
        Observation previous = !firstRead ? track.observation : Observation.clean(snapshot);
        Step step = BabysitMonitorRules.observe(previous, snapshot);
        track.observation = step.observation();
        List<BabysitEvent> events = new ArrayList<>(step.events());
        if (firstRead) {
            // The engagement's first delivery states the PR as it stands, even
            // when nothing changed against the clean baseline: the babysitter
            // must not sit waiting for a delta that red, conflicting or
            // reviewed news may otherwise take a long time to produce.
            events.add(BabysitEvent.of(BabysitEvent.Kind.FIRST_STATUS));
        }
        if (!events.isEmpty()) {
            List<BabysitEvent> before = track.pending;
            track.pending = BabysitMonitorRules.coalesce(track.pending, events);
            track.readOnlySent = false;
            if (!track.pending.equals(before)) {
                track.resetSkipLogs();
            }
            LOG.log(Level.INFO, "Babysitting PR #" + pairing.prNumber() + " of " + pairing.watchedId()
                    + ": observed " + describe(events) + "; pending " + describe(track.pending));
        }
        if (!track.pending.isEmpty()) {
            deliver(store, current, track, snapshot);
        }
    }

    private void deliver(ApplicationStateStore store, BabysitPairing pairing, Track track, Snapshot snapshot) {
        Verdict verdict = await(guard.check(pairing, snapshot.headRefName(), snapshot.headRefOid()), GUARD_WAIT)
                .orElseGet(() -> new Verdict.GitFailed("The write check did not complete"));
        if (!(verdict instanceof Verdict.WatchedBusy)) {
            track.busyLogged = false;
        }
        switch (verdict) {
            case Verdict.WatchedBusy busy -> {
                if (!track.busyLogged) {
                    LOG.log(Level.INFO, "Babysitting PR #" + pairing.prNumber() + " of " + pairing.watchedId()
                            + ": the watched session is busy; " + track.pending.size() + " event(s) wait");
                    track.busyLogged = true;
                }
            }
            case Verdict.GitFailed failed -> {
                LOG.log(Level.WARNING, "The write check of babysat PR #" + pairing.prNumber() + " failed: "
                        + failed.message());
                recordProblem(pairing.babysitterId(), BabysitProblem.error(failed.message()));
                backOffDelivery(track);
            }
            case Verdict.HeadMoved moved -> {
                if (!track.readOnlySent) {
                    Optional<WakeOutcome> outcome = wakeWith(store, pairing, track, snapshot, verdict);
                    if (delivered(outcome)) {
                        track.readOnlySent = true;
                        track.deliveryBackoffMs = 0;
                        clearProblem(pairing.babysitterId());
                    } else if (failed(outcome)) {
                        recordProblem(pairing.babysitterId(),
                                BabysitProblem.error(((WakeOutcome.Failed) outcome.get()).message()));
                        backOffDelivery(track);
                    }
                }
            }
            case Verdict.Allowed allowed -> {
                Optional<WakeOutcome> outcome = wakeWith(store, pairing, track, snapshot, verdict);
                if (delivered(outcome)) {
                    track.pending = List.of();
                    track.resetSkipLogs();
                    track.readOnlySent = false;
                    track.deliveryBackoffMs = 0;
                    clearProblem(pairing.babysitterId());
                } else if (failed(outcome)) {
                    recordProblem(pairing.babysitterId(),
                            BabysitProblem.error(((WakeOutcome.Failed) outcome.get()).message()));
                    backOffDelivery(track);
                }
            }
        }
    }

    /** Writes the delta for {@code verdict} and wakes the babysitter with it; empty when no wake was attempted or it did not finish. */
    private Optional<WakeOutcome> wakeWith(ApplicationStateStore store, BabysitPairing pairing, Track track,
                                           Snapshot snapshot, Verdict verdict) {
        if (wakesHeld.test(pairing.babysitterId())) {
            // A re-attach has not confirmed that the detached watcher can no
            // longer run this conversation: fail closed, the events wait.
            if (!track.heldLogged) {
                LOG.log(Level.INFO, "Babysitter " + pairing.babysitterId() + " may still belong to a detached"
                        + " watcher; its " + track.pending.size() + " event(s) wait for the re-attach");
                track.heldLogged = true;
            }
            return Optional.of(new WakeOutcome.Skipped(BabysitWakePolicy.Decision.SKIP_BUSY, Optional.empty()));
        }
        track.heldLogged = false;
        if (BabysitLocks.isHeld(BabysitLocks.runLockFile(baseDir, pairing.babysitterId()))) {
            // A detached watcher's headless run of this very conversation is
            // still in flight (the IDE restarted under it): never run it twice.
            if (!track.runLogged) {
                LOG.log(Level.INFO, "Babysitter " + pairing.babysitterId() + " is still running headlessly in the"
                        + " detached watcher; not woken");
                track.runLogged = true;
            }
            return Optional.of(new WakeOutcome.Skipped(BabysitWakePolicy.Decision.SKIP_BUSY, Optional.empty()));
        }
        track.runLogged = false;
        Path instructions = BabysitInstructions.fileFor(baseDir, pairing.watchedId(), pairing.prNumber());
        Instant at = Instant.ofEpochMilli(clock.getAsLong());
        Path delta;
        try {
            delta = BabysitDelta.write(baseDir, pairing.watchedId(), pairing.prNumber(), at,
                    BabysitDelta.render(pairing, snapshot, track.pending, verdict, instructions, at));
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not write the babysitting delta for PR #" + pairing.prNumber(), e);
            return Optional.empty();
        }
        try {
            BabysitDelta.prune(baseDir, pairing.watchedId(), pairing.prNumber(), BabysitDelta.KEEP);
        } catch (IOException e) {
            LOG.log(Level.DEBUG, () -> "Could not prune old babysitting deltas: " + e);
        }
        String pointer = BabysitDelta.pointer(pairing.prNumber(), delta);
        if (!BabysitWakePolicy.isWakePointer(pointer)) {
            LOG.log(Level.WARNING, "The delta path " + delta + " cannot be a one-line wake prompt");
            return Optional.empty();
        }
        boolean marked = BabysitDelta.grantsWrite(verdict)
                && setStateIf(store, pairing, BabysitState.WATCHING, BabysitState.ACTING);
        CompletableFuture<WakeOutcome> wake;
        try {
            wake = waker.wake(pairing, pointer);
        } catch (RuntimeException e) {
            wake = CompletableFuture.completedFuture(new WakeOutcome.Failed(Optional.empty(), String.valueOf(e)));
        }
        if (marked) {
            // After the wake, whatever it did and however long after this tick
            // stopped waiting: the mark spans the delivery, not the agent's turn.
            wake.whenComplete((outcome, failure) -> setStateIf(store, pairing, BabysitState.ACTING,
                    BabysitState.WATCHING));
        }
        Optional<WakeOutcome> outcome = await(wake, WAKE_WAIT);
        String events = describe(track.pending);
        outcome.ifPresent(result -> logWake(pairing, events, result));
        return outcome;
    }

    /**
     * Reports a finished wake attempt: a delivery at INFO, a failure at
     * WARNING, a routine skip (retried every tick) at DEBUG. Names the pairing
     * and the event summaries only, never the session record or review text.
     */
    private static void logWake(BabysitPairing pairing, String events, WakeOutcome result) {
        String prefix = "Babysitting PR #" + pairing.prNumber() + " of " + pairing.watchedId() + " (babysitter "
                + pairing.babysitterId() + "): wake for " + events;
        switch (result) {
            case WakeOutcome.Submitted submitted -> LOG.log(Level.INFO, prefix + " delivered");
            case WakeOutcome.Resumed resumed -> LOG.log(Level.INFO, prefix + " delivered by resuming");
            case WakeOutcome.Failed failed -> LOG.log(Level.WARNING, prefix + " failed: " + failed.message());
            case WakeOutcome.Skipped skipped -> LOG.log(Level.DEBUG, () -> prefix + " skipped: " + skipped.reason());
            case WakeOutcome.Inactive inactive -> LOG.log(Level.DEBUG, () -> prefix + " skipped: no active engagement");
        }
    }

    private static String describe(List<BabysitEvent> events) {
        return events.isEmpty() ? "none"
                : String.join(", ", events.stream().map(BabysitEvent::describe).toList());
    }

    private static boolean failed(Optional<WakeOutcome> outcome) {
        return outcome.isPresent() && outcome.get() instanceof WakeOutcome.Failed;
    }

    private static boolean delivered(Optional<WakeOutcome> outcome) {
        return outcome.map(result -> switch (result) {
            case WakeOutcome.Resumed resumed -> true;
            case WakeOutcome.Submitted submitted -> true;
            case WakeOutcome.Skipped skipped -> false;
            case WakeOutcome.Inactive inactive -> false;
            case WakeOutcome.Failed failed -> false;
        }).orElse(false);
    }

    private void ensureInstructions(BabysitPairing pairing, String prBranch) {
        Path file = BabysitInstructions.fileFor(baseDir, pairing.watchedId(), pairing.prNumber());
        try {
            BabysitInstructions.writeIfAbsent(file, BabysitInstructions.baseline(pairing.prNumber(), prBranch));
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not write the babysitter instructions " + file, e);
        }
    }

    private void end(ApplicationStateStore store, BabysitPairing pairing, String why) {
        AtomicBoolean changed = new AtomicBoolean();
        ApplicationState after = store.update(state -> {
            ApplicationState updated = BabysitStateTransforms.withPairingState(state, pairing.babysitterId(),
                    BabysitState.STOPPED);
            changed.set(updated != state);
            return updated;
        });
        if (changed.get()) {
            publish.run();
            // The ended engagement's babysitter session is removed outright
            // (agent and console with it): with nothing left to watch it
            // would only linger as a row the human had to remove.
            try {
                forgetBabysitter.accept(pairing);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Could not remove the babysitter " + pairing.babysitterId()
                        + " of the ended engagement for PR #" + pairing.prNumber() + ": " + e);
            }
        }
        tracks.remove(pairing.babysitterId());
        problems.remove(pairing.babysitterId());
        LOG.log(Level.INFO, "Babysitting PR #" + pairing.prNumber() + " of " + pairing.watchedId() + " ended: " + why);
        boolean filesShared = after.pairings().stream().anyMatch(other -> other.state() != BabysitState.STOPPED
                && other.watchedId().equals(pairing.watchedId()) && other.prNumber() == pairing.prNumber());
        if (!filesShared) {
            try {
                BabysitDelta.deleteAll(baseDir, pairing.watchedId(), pairing.prNumber());
            } catch (IOException e) {
                LOG.log(Level.DEBUG, () -> "Could not clean up the babysitting files of PR #" + pairing.prNumber()
                        + ": " + e);
            }
        }
    }

    /** Compare-and-set of the pairing's state; publishes and answers true when it changed. */
    private boolean setStateIf(ApplicationStateStore store, BabysitPairing pairing, BabysitState expected,
                               BabysitState next) {
        AtomicBoolean changed = new AtomicBoolean();
        store.update(state -> {
            ApplicationState updated = BabysitStateTransforms.withPairingStateIf(state, pairing.babysitterId(),
                    expected, next);
            changed.set(updated != state);
            return updated;
        });
        if (changed.get()) {
            publish.run();
        }
        return changed.get();
    }

    private void backOffRead(Track track) {
        track.readBackoffMs = BabysitMonitorRules.nextBackoffDelayMs(track.readBackoffMs, backoffInitialMs);
        track.retryAfterMs = clock.getAsLong() + track.readBackoffMs;
    }

    /** One more failed delivery: its own streak backs off exponentially, as failed reads do. */
    private void backOffDelivery(Track track) {
        track.deliveryBackoffMs = BabysitMonitorRules.nextBackoffDelayMs(track.deliveryBackoffMs, backoffInitialMs);
        track.retryAfterMs = clock.getAsLong() + track.deliveryBackoffMs;
    }

    private static boolean hasRow(ApplicationState state, ManagedSessionId id) {
        return DrydockSessionService.findIn(state, id) != null;
    }

    /** {@code future}'s value within {@code wait}; empty on timeout or failure, and on interrupt (flag restored). */
    private static <T> Optional<T> await(CompletableFuture<T> future, Duration wait) {
        try {
            return Optional.ofNullable(future.get(wait.toNanos(), TimeUnit.NANOSECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException | TimeoutException e) {
            LOG.log(Level.DEBUG, () -> "A babysitting step did not complete: " + e);
            return Optional.empty();
        }
    }
}
