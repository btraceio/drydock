package app.drydock.intellij.agent;

import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SshRemote;
import app.drydock.domain.WorkspaceBoxBinding;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.workspace.RemoteSessionLiveness;

import com.intellij.icons.AllIcons;

import javax.swing.Icon;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the agent tab's commands are, in which states they appear, and which
 * one click on the lifecycle actually means — as pure functions of a
 * {@link State} snapshot.
 *
 * <p>The tab, the strip and the task tree each render the same session
 * behind different Swing machinery, and before this class existed each
 * re-derived the same six decisions (which primary action, what disables
 * it, what the busy label says) in its own copy. The copies drifted: the
 * strip held its primary button off during a move but the tab header did
 * not, and a session mid-start could be stopped from one surface while the
 * other still offered Resume. This class is the one derivation; every
 * surface calls it and only owns the placement.</p>
 *
 * <h2>The busy guard (A11)</h2>
 *
 * <p>Starting, stopping, moving and transferring are spans where an
 * operation is already in flight on this session's behalf: a process is
 * coming up or going down, a console is on its way to another window, or a
 * transfer is swapping the provider. During such a span every command here
 * is off — a second click could only race the first — except that the
 * lifecycle of a session that is already running (Deactivate) stays a
 * question about the present, and the only reason to hold it off is that
 * another lifecycle operation owns the session. {@link #lifecycleEnabled}
 * encodes that asymmetry: busy always wins, but for a stopped session the
 * remaining blocker is only {@code unsupportedAgent} — an agent this build
 * cannot run has nothing to start and, worse, nothing to resume into (the
 * resume would pick a provider at random or fail at the command builder).</p>
 *
 * <p>Everything here is memory-only and safe on any thread. {@link #stateOf}
 * reads the registry and the transfer table in place — it never copies the
 * registry's starting/moving sets and never scans the catalog — so a
 * per-update caller stays O(1) per action (A5, A6). The resume answer may
 * have been warmed by a cache owned elsewhere ({@code TaskTreeInputs});
 * {@link #resumable} is the single cold fallback, through the real
 * {@link AgentStripText} rules.</p>
 */
public final class SessionCommands {

    private SessionCommands() {
    }

    /**
     * The remote Stops this IDE has accepted and not yet seen conclude: the
     * synchronous busy fact the contract orders <em>before</em> the blocking
     * kill (component 6, INV-8). The service's own STOPPING mark is written
     * on its executor after the click returns, and the execution's
     * stop-requested only after the kill concludes — neither can answer a
     * second click that lands inside that window — so the command layer
     * claims the stop on the click's own thread, before the service call.
     * Memory-only and application-level, like the liveness map; cleared on
     * every completion path of the accepted stop
     * ({@link #releaseRemoteStop}).
     */
    private static final Set<ManagedSessionId> REMOTE_STOPS_IN_FLIGHT =
            ConcurrentHashMap.newKeySet();

    /**
     * Claims {@code id}'s remote Stop — the synchronous in-flight guard,
     * taken by the handler on the click before the service call. False
     * means one is already in flight and the click is ignored: it could
     * only race the first kill.
     */
    static boolean claimRemoteStop(ManagedSessionId id) {
        return REMOTE_STOPS_IN_FLIGHT.add(id);
    }

    /**
     * Releases {@code id}'s remote Stop: the accepted stop concluded — on
     * success, failure or a synchronous seam throw alike — so the busy fact
     * must not outlive the operation it guarded.
     */
    static void releaseRemoteStop(ManagedSessionId id) {
        REMOTE_STOPS_IN_FLIGHT.remove(id);
    }

    /** Whether an accepted remote Stop of {@code id} has not concluded. */
    static boolean remoteStopInFlight(ManagedSessionId id) {
        return REMOTE_STOPS_IN_FLIGHT.contains(id);
    }

    /** The primary action of a session's tab, in the states a session can be seen in. */
    public enum Lifecycle {
        /** The agent runs here; the command ends it. */
        DEACTIVATE("Deactivate", AllIcons.Actions.Suspend),
        /** The agent runs, but this window does not show it; the command shows the existing execution, never starts one. */
        SHOW_AGENT("Show agent", AllIcons.Actions.Show),
        /** The agent is stopped with a conversation to resume into. */
        RESUME("Resume", AllIcons.Actions.Resume),
        /** The agent is stopped with nothing recorded; the only way forward is a fresh conversation. */
        START("Start", AllIcons.Actions.Execute);

        private final String label;
        private final Icon icon;

        Lifecycle(String label, Icon icon) {
            this.label = label;
            this.icon = icon;
        }

        public String label() {
            return label;
        }

        public Icon icon() {
            return icon;
        }
    }

    /** The secondary commands a session's tab offers, independent of run state. */
    public enum Command {
        /** Opens the session's console in its own worktree's project window. */
        OWN_PROJECT("Project window", AllIcons.Actions.MoveTo2),
        /** Opens the session's repository's main checkout in its own IDE window. */
        MAIN_PROJECT("Main project window", AllIcons.Actions.MoveTo2),
        /** Opens the session's changes for review. */
        CHANGES("Changes", AllIcons.Actions.Diff),
        /** Moves the live session to another agent provider. */
        TRANSFER("Transfer…", AllIcons.Actions.Refresh),
        /** Marks the session done and tidies up after it. */
        DONE("Done…", AllIcons.Actions.Checked);

        private final String label;
        private final Icon icon;

        Command(String label, Icon icon) {
            this.label = label;
            this.icon = icon;
        }

        public String label() {
            return label;
        }

        public Icon icon() {
            return icon;
        }
    }

    /**
     * One session's command-relevant state, all memory-read booleans: what
     * runs here, whether a conversation exists to resume, and the four
     * in-flight spans the busy guard covers.
     *
     * @param running              a live process for this session exists anywhere in this IDE
     * @param resumable            a stopped session has a conversation to resume into
     * @param starting             a Start/Resume click is in flight (the process is not yet live)
     * @param stopping             a stop was requested and the process is still going down
     * @param moving               the console is on its way to another window
     * @param transferring         a provider transfer is swapping this session's agent
     * @param unsupportedAgent     this build cannot run the session's agent kind
     * @param detachedFromThisWindow {@code running} but this window does not show it —
     *                             a window-scoped fact (A6); the global scope never sets it
     * @param box                  the session's workspace-box binding, empty for a local
     *                             row — a row is remote iff this is present
     * @param liveness             the detached liveness this IDE last learned from the
     *                             box (see {@link RemoteSessionLiveness}); empty when
     *                             the row is local, or when nothing has probed the
     *                             remote row yet
     */
    public record State(boolean running, boolean resumable, boolean starting, boolean stopping,
                        boolean moving, boolean transferring, boolean unsupportedAgent,
                        boolean detachedFromThisWindow,
                        Optional<WorkspaceBoxBinding> box, Optional<RemoteSessionLiveness.State> liveness,
                        Optional<SshRemote> sshRemote) {

        /**
         * As the canonical constructor with no remote facts: the state every
         * pre-workspace-box call site built, and still the state of every
         * local row.
         */
        public State(boolean running, boolean resumable, boolean starting, boolean stopping,
                     boolean moving, boolean transferring, boolean unsupportedAgent,
                     boolean detachedFromThisWindow) {
            this(running, resumable, starting, stopping, moving, transferring, unsupportedAgent,
                    detachedFromThisWindow, Optional.empty(), Optional.empty(), Optional.empty());
        }

        /** The state before the ssh-remote arm: a box row or a local row. */
        public State(boolean running, boolean resumable, boolean starting, boolean stopping,
                     boolean moving, boolean transferring, boolean unsupportedAgent,
                     boolean detachedFromThisWindow,
                     Optional<WorkspaceBoxBinding> box, Optional<RemoteSessionLiveness.State> liveness) {
            this(running, resumable, starting, stopping, moving, transferring, unsupportedAgent,
                    detachedFromThisWindow, box, liveness, Optional.empty());
        }

        /**
         * The globally scoped state: no window is attached to it, so a live
         * session is never detached and the task tree's deliberate
         * Deactivate (A6) keeps its meaning.
         */
        public State(boolean running, boolean resumable, boolean starting, boolean stopping,
                     boolean moving, boolean transferring, boolean unsupportedAgent) {
            this(running, resumable, starting, stopping, moving, transferring, unsupportedAgent, false);
        }
    }

    /**
     * The primary action. A window that does not show its globally live
     * execution offers Show agent first (A6, reconnect-first): the existing
     * execution is shown or raised, never started or deactivated from a
     * detached view. Past that, running sessions deactivate, stopped ones
     * resume what they can.
     *
     * <p>One remote exception to that order: a row bound to a workspace box
     * that no window here shows, which the box says is ALIVE, offers
     * Deactivate — the explicit Stop — without requiring a Resume first
     * (contract component 6). Its agent runs in the box's tmux, not in any
     * execution this IDE owns, so the attach-first rule would strand the
     * only agent nothing here can reach; the attach itself stays available
     * (the task tree's Resume) once the row is no longer offered a Stop.
     * Every other verdict — DEAD, UNKNOWN, a stopped or gone box, or a row
     * not probed yet — keeps Resume or Start: the box has not said an agent
     * is there, so a Stop would claim one.</p>
     */
    public static Lifecycle lifecycle(State state) {
        if (state.detachedFromThisWindow()) {
            return Lifecycle.SHOW_AGENT;
        }
        if (state.running()) {
            return Lifecycle.DEACTIVATE;
        }
        if (state.box().isPresent()
                && state.liveness().orElse(RemoteSessionLiveness.State.UNKNOWN)
                        == RemoteSessionLiveness.State.ALIVE) {
            return Lifecycle.DEACTIVATE;
        }
        return state.resumable() ? Lifecycle.RESUME : Lifecycle.START;
    }

    /** Whether an operation is already in flight for this session and a click could only race it. */
    public static boolean busy(State state) {
        return state.starting() || state.stopping() || state.moving() || state.transferring();
    }

    /**
     * Whether the lifecycle command is clickable. Busy always wins — the
     * session belongs to the in-flight operation. Past that, a running
     * session (shown here or detached) can always be deactivated or shown,
     * while a stopped one can start unless this build cannot run its agent
     * at all.
     */
    public static boolean lifecycleEnabled(State state) {
        return !busy(state) && (state.running() || !state.unsupportedAgent());
    }

    /** The tab's Done command: the same busy guard, no other blocker. */
    public static boolean doneEnabled(State state) {
        return !busy(state);
    }

    /** The tab's own-project-window command: the same busy guard, no other blocker. */
    public static boolean ownProjectEnabled(State state) {
        return !busy(state);
    }

    /** The tab's main-project-window command: the same busy guard, no other blocker. */
    public static boolean mainProjectEnabled(State state) {
        return !busy(state);
    }

    /**
     * What the tab says while commands are off, in precedence order
     * Starting… &gt; Deactivating… &gt; Opening project window… &gt;
     * Transferring…; empty when nothing is in flight. A label that names
     * the operation tells the user why their click did nothing; several
     * spans can overlap (a transfer stops the old agent while a move may
     * already be queued), and the first-cause order keeps one line honest.
     */
    public static Optional<String> busyLabel(State state) {
        if (state.starting()) {
            return Optional.of("Starting…");
        }
        if (state.stopping()) {
            return Optional.of("Deactivating…");
        }
        if (state.moving()) {
            return Optional.of("Opening project window…");
        }
        if (state.transferring()) {
            return Optional.of("Transferring…");
        }
        return Optional.empty();
    }

    /**
     * Whether a stopped session has a conversation to resume into. A warmed
     * answer ({@code known}, from a cache that already asked the provider)
     * wins outright; only a cold caller falls back to the strip's own rules,
     * which keep Resume for a session with an agent session id when the
     * provider cannot be asked — the one sanctioned cold fallback in the
     * command layer.
     */
    public static boolean resumable(Optional<Boolean> known, boolean hasAgentSessionId) {
        return known.orElseGet(() -> AgentStripText.resumable(hasAgentSessionId, Optional.empty()));
    }

    /**
     * The session's globally scoped {@link State}: one memory-only read of
     * the registry, the transfer table and the session row. Safe on any
     * thread. Uses the registry's O(1) {@code isStarting}/{@code isMoving}
     * probes — never a copy of its starting/moving sets — and never looks
     * at the disk.
     */
    public static State stateOf(ManagedAgentSession session, Optional<Boolean> knownResumable) {
        // Not window-scoped: the global scope (the task tree) deliberately
        // deactivates a live session wherever it runs, so it never sees the
        // session as detached.
        return stateOf(session, knownResumable, true);
    }

    /**
     * The session's window-scoped {@link State} for a surface in one
     * window: {@code shownHere} says whether <em>that</em> window shows a
     * live execution of the session — one read the caller already makes
     * ({@code AgentExecutionService.getInstance(project).isRunning(id)}) —
     * so the caller computes one state object instead of re-deriving a
     * second, global snapshot. Same memory-only reads as the global
     * overload; safe on any thread.
     */
    public static State stateOf(ManagedAgentSession session, Optional<Boolean> knownResumable,
                                boolean shownHere) {
        AgentExecutionRegistry registry = AgentExecutionRegistry.getInstance();
        ManagedSessionId id = session.id();
        boolean running = registry.isRunning(id);
        boolean stopping = registry.execution(id)
                .map(execution -> execution.isRunning() && execution.stopRequested())
                .orElse(false)
                // An accepted remote Stop is in flight: the claim is the
                // synchronous busy fact the handler takes on the click,
                // before the blocking kill — the service's own marks land
                // too late to guard a second click. Only a row bound to a
                // box is ever claimed, so a local row's state stays
                // byte-identical to the pre-remote shape.
                || (session.workspaceBox().isPresent() && remoteStopInFlight(id));
        return new State(
                running,
                resumable(knownResumable, session.agentSessionId().isPresent()),
                registry.isStarting(id),
                stopping,
                registry.isMoving(id),
                SessionTransfer.inProgress(id),
                session.status() == SessionStatus.UNSUPPORTED_AGENT,
                running && !shownHere,
                session.workspaceBox(),
                remoteLivenessOf(session),
                sshRemoteOf(session));
    }

    /**
     * The detached liveness this IDE last learned for {@code session}'s box,
     * straight from {@link RemoteSessionLiveness} — a memory read, never a
     * probe: the surfaces must not call {@code BoxShell} (they paint on the
     * EDT, and the box is asked at most once per revalidation pass). A
     * local row never reads the map, so its state stays byte-identical to
     * the pre-remote shape; a remote row with no verdict yet reads empty,
     * which the display rules treat as {@code Unknown}.
     */
    private static Optional<RemoteSessionLiveness.State> remoteLivenessOf(ManagedAgentSession session) {
        if (session.workspaceBox().isEmpty()) {
            return Optional.empty();
        }
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        if (plugin == null) {
            return Optional.empty();
        }
        return plugin.remoteSessionLiveness().state(session.id());
    }

    /**
     * The SSH remote of {@code session}'s repository — the ssh-remote arm's
     * remote fact, derived like the service derives it: from the session's
     * per-install repository, a memory read. A box row reads nothing here
     * (its remote is the binding's) and a local row reads empty.
     */
    private static Optional<SshRemote> sshRemoteOf(ManagedAgentSession session) {
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        if (plugin == null) {
            return Optional.empty();
        }
        return plugin.stateStore().state().repositories().stream()
                .filter(repository -> repository.id().equals(session.repositoryId()))
                .findFirst()
                .flatMap(repository -> Optional.ofNullable(repository.remote()));
    }

    /**
     * The status line a remote row's surfaces show: the box name and the
     * liveness state (see {@link AgentStripText#remoteStatusText}), never a
     * working/idle claim — the activity monitor cannot see a box-side agent
     * (OQ10). Empty for a local row, so a caller that shows the line only
     * when present keeps the local presentation untouched.
     */
    public static Optional<String> remoteStatusLine(State state) {
        return state.box().map(box -> AgentStripText.remoteStatusText(
                state.running(), state.liveness(), box.boxName()));
    }
}
