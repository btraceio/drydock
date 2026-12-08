package app.drydock.intellij.session;

import app.drydock.agent.api.AgentKind;
import app.drydock.app.ApplicationStateStore;
import app.drydock.babysit.BabysitInstructions;
import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitStartRefusal;
import app.drydock.babysit.BabysitState;
import app.drydock.babysit.BabysitStateTransforms;
import app.drydock.babysit.BabysitWriteGuard;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.Repository;
import app.drydock.domain.SessionActivity;
import app.drydock.domain.SessionMode;
import app.drydock.git.GitCommandFailedException;
import app.drydock.git.GitException;
import app.drydock.git.GitStatusService;
import app.drydock.git.GitStatusService.DetachedWorktree;
import app.drydock.git.GitStatusService.RemoteBranchTip;
import app.drydock.intellij.DrydockSessionsListener;
import app.drydock.intellij.agent.AgentConsoleHost;
import app.drydock.intellij.agent.LaunchClaims;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The babysitting lifecycle of {@link DrydockSessionService}: starting a
 * babysitter for a pull request (refusals, the pairing reservation, the
 * detached worktree, the launch and its rollback), stopping an engagement
 * from either side (the watched session's Stop Babysitting, its own row's
 * Forget, or the watched session's Forget cascading to it), and the write
 * guard a babysitter's pushes pass through.
 *
 * <p>Behaviour-preserving extraction: the flow ran on the service (over the
 * reviewability cap since #139); every scenario is covered by
 * {@code BabysitLifecycleTest} against the same public entry points, which
 * the service now delegates to.</p>
 *
 * <p>The launch machinery it reuses — prepare, launch, delete, and the
 * state-file session lookup — reaches back into the service through the
 * {@link Host} seam; everything else is held directly: the single-writer
 * state store (C4), the executor every blocking step runs on, the launch
 * claims and the watched activity the write guard consults, the console
 * host a cancelled launch stops its agent through, and the git seam
 * ({@link BabysitGit}) the worktree and the remote tip run through.</p>
 */
public final class BabysitLifecycle {

    private static final Logger LOG = System.getLogger(BabysitLifecycle.class.getName());

    /** The service half the lifecycle reuses for its rows' launches and removals. */
    interface Host {

        /** As {@link DrydockSessionService#prepareSession(Path, Path, AgentKind, String, SessionMode)}. */
        CompletableFuture<ManagedAgentSession> prepareSession(Path repoRoot, Path repositoryRoot, AgentKind kind,
                String displayName, SessionMode mode);

        /** As {@link DrydockSessionService#launchSession(ManagedAgentSession, Optional)}. */
        CompletableFuture<ManagedAgentSession> launchSession(ManagedAgentSession prepared,
                Optional<String> initialPrompt);

        /** As {@link DrydockSessionService#deleteSession(ManagedSessionId)}: the Forget, cascade included. */
        CompletableFuture<Void> deleteSession(ManagedSessionId sessionId);

        /** The row with {@code sessionId} in {@code state}, or null. */
        ManagedAgentSession sessionIn(ApplicationState state, ManagedSessionId sessionId);

        /** Unwraps a layered completion failure to its cause. */
        Throwable unwrapFailure(Throwable failure);
    }

    private final Host host;
    private final CompletableFuture<Void> initialization;
    private final Supplier<ApplicationStateStore> stateStore;
    private final ExecutorService executor;
    private final SessionEnds ends;
    private final LaunchClaims claims;
    private final AgentConsoleHost consoles;
    private final BabysitGit babysitGit;

    /** The watched session's last reported activity (empty: none reported), for the write guard's busy answer. */
    private final Function<ManagedSessionId, Optional<SessionActivity>> watchedActivity;

    BabysitLifecycle(Host host, CompletableFuture<Void> initialization,
            Supplier<ApplicationStateStore> stateStore, ExecutorService executor, SessionEnds ends,
            LaunchClaims claims, AgentConsoleHost consoles, BabysitGit babysitGit,
            Function<ManagedSessionId, Optional<SessionActivity>> watchedActivity) {
        this.host = Objects.requireNonNull(host, "host");
        this.initialization = Objects.requireNonNull(initialization, "initialization");
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.ends = Objects.requireNonNull(ends, "ends");
        this.claims = Objects.requireNonNull(claims, "claims");
        this.consoles = Objects.requireNonNull(consoles, "consoles");
        this.babysitGit = Objects.requireNonNull(babysitGit, "babysitGit");
        this.watchedActivity = Objects.requireNonNull(watchedActivity, "watchedActivity");
    }

    // ---- starting ------------------------------------------------------------

    /** The display name every babysitter row gets; the UI tells babysitters apart by pairing, not by name. */
    static String babysitterName(int prNumber) {
        return "babysit PR #" + prNumber;
    }

    /**
     * A babysitter start that passed its refusals: {@link #pairing()} is
     * already persisted (state {@link BabysitState#WATCHING}), and {@link
     * #started()} completes once the detached worktree exists and the agent
     * is RUNNING, or exceptionally after the start was rolled back -- the
     * pairing removed, the babysitter row forgotten if it had been
     * persisted, and the worktree removed if this start created it.
     */
    public record BabysitLaunch(BabysitPairing pairing, CompletableFuture<BabysitStarted> started) {
        public BabysitLaunch {
            Objects.requireNonNull(pairing, "pairing");
            Objects.requireNonNull(started, "started");
        }
    }

    /**
     * A babysitter that is running: its row, and the worktree it runs in.
     * {@code worktree.baseCommit()} is the PR branch's remote tip the
     * worktree was checked out at -- the known base the write guard compares
     * the remote against until the monitor records a newer one.
     */
    public record BabysitStarted(ManagedAgentSession babysitter, DetachedWorktree worktree) {
        public BabysitStarted {
            Objects.requireNonNull(babysitter, "babysitter");
            Objects.requireNonNull(worktree, "worktree");
        }
    }

    /** A babysitter start refused before anything was persisted, created or launched. */
    public static final class BabysitStartRefusedException extends IllegalStateException {

        private final BabysitStartRefusal reason;

        BabysitStartRefusedException(BabysitStartRefusal reason) {
            super(reason.message());
            this.reason = reason;
        }

        public BabysitStartRefusal reason() {
            return reason;
        }
    }

    /**
     * A babysitter start whose engagement was stopped -- by Stop Babysitting
     * or by deleting the watched session -- after its pairing was reserved
     * and before its agent launched: the launch is cancelled and rolled back
     * (the worktree it created removed, the pairing dropped).
     */
    public static final class BabysitStartCancelledException extends IllegalStateException {
        BabysitStartCancelledException(int prNumber) {
            super("Babysitting PR #" + prNumber + " was stopped before its babysitter launched; nothing was started");
        }
    }

    /** What the refusal checks resolved, carried to the reservation. */
    private record BabysitTarget(ManagedAgentSession watched, Repository repository, Path directory) {
    }

    /**
     * Starts a babysitter for {@code watchedId}'s pull request {@code
     * prNumber}, whose head branch is {@code prBranch} -- both already
     * resolved by the caller's PR join; this method does not look the PR up.
     *
     * <p>On the executor, in order: the cheap refusals against a snapshot
     * (the PR branch must be a plain ref name, the watched row must exist,
     * be local, be an agent session (not TERMINAL), not be a babysitter and
     * not be babysat already, its repository must be known, and the worktree
     * directory must not exist);
     * the babysitter row's metadata is minted (nothing persisted); then ONE
     * store update re-checks the pairing refusals against the state it
     * transforms and inserts the {@link BabysitPairing} -- so two concurrent
     * starts cannot both pass. The returned future completes there, with the
     * pairing and the still-running start, or exceptionally with a {@link
     * BabysitStartRefusedException} naming the reason.</p>
     *
     * <p>The start then creates a detached worktree at the PR branch's
     * freshly fetched remote tip (a failed fetch falls back to the last-known
     * remote-tracking ref and is logged), and launches the watched session's
     * agent kind there in {@link SessionMode#WRITES}, recorded under the
     * watched session's main checkout with that worktree as its worktree
     * root (no branch of its own, so {@code branchCreatedHere} stays false).
     * Its first message points it at {@code instructionsFile}, whose
     * baseline ({@link BabysitInstructions#baseline}) this start writes when
     * the file is absent -- only after the reservation passed, never for a
     * refused start; the monitor keeps it from then on. MCP access is minted like any launch's, with spawning
     * forbidden.</p>
     *
     * <p>The launch is tied to the reservation: a Stop Babysitting or a
     * deletion of the watched session that ends the pairing during the
     * worktree add cancels the launch ({@link BabysitStartCancelledException};
     * the new worktree is removed and the pairing dropped), and one that
     * lands while the agent launches gets that agent stopped once it is
     * registered.</p>
     */
    public CompletableFuture<BabysitLaunch> startBabysitter(ManagedSessionId watchedId, int prNumber,
                                                            String prBranch, Path instructionsFile) {
        Objects.requireNonNull(watchedId, "watchedId");
        Objects.requireNonNull(prBranch, "prBranch");
        Objects.requireNonNull(instructionsFile, "instructionsFile");
        if (prNumber <= 0) {
            throw new IllegalArgumentException("prNumber must be positive: " + prNumber);
        }
        return initialization
                .thenApplyAsync(unused -> {
                    ends.seedClaimedIdsOnce();
                    return babysitTarget(watchedId, prNumber, prBranch);
                }, executor)
                .thenComposeAsync(target -> host.prepareSession(target.directory(), target.repository().root(),
                                target.watched().agentKind(), babysitterName(prNumber), SessionMode.WRITES)
                        .thenApplyAsync(prepared -> reserveBabysitter(target,
                                prepared.withWorktreeRoot(Optional.of(target.directory())), prNumber, prBranch,
                                instructionsFile), executor), executor);
    }

    /** The snapshot refusals; blocking (the config read, the directory probe), executor only. */
    private BabysitTarget babysitTarget(ManagedSessionId watchedId, int prNumber, String prBranch) {
        if (!GitStatusService.isRefComponent(prBranch)) {
            throw new BabysitStartRefusedException(BabysitStartRefusal.INVALID_PR_BRANCH);
        }
        ApplicationState snapshot = stateStore.get().state();
        Optional<BabysitStartRefusal> refusal = BabysitStateTransforms.startRefusal(snapshot, watchedId);
        if (refusal.isPresent()) {
            throw new BabysitStartRefusedException(refusal.get());
        }
        ManagedAgentSession watched = host.sessionIn(snapshot, watchedId);
        Repository repository = snapshot.repositories().stream()
                .filter(candidate -> candidate.id().equals(watched.repositoryId()))
                .findFirst()
                .orElseThrow(() -> new BabysitStartRefusedException(BabysitStartRefusal.REPOSITORY_UNKNOWN));
        Path directory = babysitGit.directoryFor(repository.displayName(), prNumber).toAbsolutePath().normalize();
        if (Files.exists(directory)) {
            throw new BabysitStartRefusedException(BabysitStartRefusal.WORKTREE_EXISTS);
        }
        return new BabysitTarget(watched, repository, directory);
    }

    /** The authoritative refusal check and the pairing insert, as one transform; then the start. */
    private BabysitLaunch reserveBabysitter(BabysitTarget target, ManagedAgentSession prepared, int prNumber,
                                            String prBranch, Path instructionsFile) {
        BabysitPairing pairing = new BabysitPairing(prepared.id(), target.watched().id(),
                target.watched().repositoryId(), prNumber, BabysitState.WATCHING);
        AtomicReference<BabysitStartRefusal> refused = new AtomicReference<>();
        stateStore.get().update(state -> {
            Optional<BabysitStartRefusal> refusal = BabysitStateTransforms.startRefusal(state, pairing.watchedId());
            refused.set(refusal.orElse(null));
            return refusal.isPresent() ? state : BabysitStateTransforms.withPairingAdded(state, pairing);
        });
        if (refused.get() != null) {
            throw new BabysitStartRefusedException(refused.get());
        }
        DrydockSessionsListener.publishChanged();
        // Only now, with every refusal passed: a refused start leaves no
        // file behind, and the baseline never carries an unchecked branch.
        // Before the launch, so the first prompt's file is there to read; a
        // failure is logged and the monitor writes it on first sight.
        try {
            BabysitInstructions.writeIfAbsent(instructionsFile, BabysitInstructions.baseline(prNumber, prBranch));
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, () -> "Could not write the babysitter instructions " + instructionsFile + ": " + e);
        }
        String prompt = babysitterPrompt(prNumber, target.watched(), instructionsFile);
        return new BabysitLaunch(pairing, launchReservedBabysitter(target, prepared, prNumber, prBranch, prompt));
    }

    private CompletableFuture<BabysitStarted> launchReservedBabysitter(BabysitTarget target,
                                                                       ManagedAgentSession prepared, int prNumber,
                                                                       String prBranch, String prompt) {
        Path root = target.repository().root();
        AtomicBoolean worktreeCreated = new AtomicBoolean();
        CompletableFuture<BabysitStarted> started;
        try {
            started = CompletableFuture.supplyAsync(() -> {
                        DetachedWorktree worktree = babysitGit.addDetached(root, target.directory(), prBranch);
                        worktreeCreated.set(true);
                        worktree.fetchError().ifPresent(error -> LOG.log(Level.WARNING, () -> "Babysitter for "
                                + target.watched().id() + " starts at the last-known tip of " + prBranch
                                + "; the fetch failed: " + error));
                        return worktree;
                    }, executor)
                    .thenComposeAsync(worktree -> {
                        // The launch belongs to the reservation: a Stop or a deletion
                        // that won since then (during the worktree add) cancels it.
                        if (!reservationActive(prepared.id())) {
                            throw new BabysitStartCancelledException(prNumber);
                        }
                        return host.launchSession(prepared, Optional.of(prompt))
                                .thenApply(babysitter -> stopIfCancelled(babysitter, worktree));
                    }, executor);
        } catch (RejectedExecutionException e) {
            started = CompletableFuture.failedFuture(e);
        }
        CompletableFuture<BabysitStarted> result = new CompletableFuture<>();
        started.whenComplete((value, failure) -> {
            if (failure == null) {
                result.complete(value);
                return;
            }
            Throwable cause = host.unwrapFailure(failure);
            LOG.log(Level.WARNING, () -> "Babysitter for " + target.watched().id() + " did not start: " + cause);
            boolean addInterrupted = addMayHaveLeftDirectory(cause);
            boolean removeWorktree = worktreeCreated.get() || addInterrupted;
            rollBackBabysitter(prepared.id(), root, target.directory(), removeWorktree, addInterrupted)
                    .whenComplete((ignored, rollbackFailure) -> {
                        if (rollbackFailure != null) {
                            LOG.log(Level.WARNING, () -> "Rolling back babysitter " + prepared.id()
                                    + " failed: " + host.unwrapFailure(rollbackFailure));
                        }
                        result.completeExceptionally(cause);
                    });
        });
        return result;
    }

    /** Whether {@code babysitterId}'s reserved pairing is still there and active. */
    private boolean reservationActive(ManagedSessionId babysitterId) {
        return BabysitStateTransforms.activePairingOf(stateStore.get().state(), babysitterId).isPresent();
    }

    /**
     * The launch has registered its agent: a Stop or a deletion that ended
     * the engagement while it launched found no agent to stop, so it is
     * stopped here, as that Stop would have; the row and the worktree stay,
     * as after any Stop. Either the Stop's state write precedes this check
     * (seen here) or it follows the registration (the Stop's own stop finds
     * the agent).
     */
    private BabysitStarted stopIfCancelled(ManagedAgentSession babysitter, DetachedWorktree worktree) {
        if (!reservationActive(babysitter.id())) {
            LOG.log(Level.INFO, () -> "Babysitting by " + babysitter.id() + " stopped while it launched;"
                    + " its agent is stopped");
            try {
                consoles.stopConsole(babysitter.id());
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, () -> "Could not stop babysitter " + babysitter.id()
                        + " whose engagement stopped while it launched: " + e);
            }
        }
        return new BabysitStarted(babysitter, worktree);
    }

    /** A worktree add killed mid-way may have created the directory (and git's admin entry) already. */
    private static boolean addMayHaveLeftDirectory(Throwable cause) {
        return cause instanceof GitCommandFailedException failed
                && failed.outcome() == GitCommandFailedException.Outcome.UNKNOWN;
    }

    /**
     * Undoes a babysitter start that failed after its pairing was persisted:
     * a persisted row is forgotten through {@link Host#deleteSession} (which
     * ends any execution and, by the cascade, the pairing); the pairing is
     * then dropped directly as well, in case there was no row or the delete
     * was refused. The worktree is removed only when this start created it
     * and no row is left pointing at it; after an add that was killed
     * mid-way ({@code pruneAfter}) git's worktree entries are pruned too, so
     * a stale entry for a directory that is gone cannot block the next start.
     */
    private CompletableFuture<Void> rollBackBabysitter(ManagedSessionId babysitterId, Path root, Path directory,
                                                       boolean removeWorktree, boolean pruneAfter) {
        CompletableFuture<Void> forgotten = host.sessionIn(stateStore.get().state(), babysitterId) == null
                ? CompletableFuture.completedFuture(null)
                : host.deleteSession(babysitterId);
        return forgotten
                .handle((ignored, failure) -> {
                    if (failure != null) {
                        LOG.log(Level.WARNING, () -> "Could not forget the failed babysitter " + babysitterId
                                + ": " + host.unwrapFailure(failure));
                    }
                    return null;
                })
                .thenRunAsync(() -> {
                    stateStore.get().update(state -> BabysitStateTransforms.onSessionDeleted(state, babysitterId));
                    DrydockSessionsListener.publishChanged();
                    if (removeWorktree && host.sessionIn(stateStore.get().state(), babysitterId) == null) {
                        babysitGit.removeQuietly(root, directory);
                        if (pruneAfter) {
                            babysitGit.pruneQuietly(root);
                        }
                    }
                }, executor);
    }

    // ---- the babysitter's prompt --------------------------------------------

    /**
     * The babysitter's first message: a pointer, not the instructions. The
     * instructions live in a file the caller keeps current, so they can grow
     * and change without a relaunch and stay out of the command line.
     */
    static String babysitterPrompt(int prNumber, ManagedAgentSession watched, Path instructionsFile) {
        return "You are the Drydock babysitter for pull request #" + prNumber + " of the session \""
                + oneLineName(watched.displayName()) + "\" (" + watched.id() + "). This worktree is a "
                + "detached checkout of that pull request's branch. Read your full instructions now from "
                + instructionsFile.toAbsolutePath().normalize() + "; Drydock keeps that file current. "
                + "After that, do nothing on your own initiative: act only when a new prompt tells you that "
                + "something changed, and then only as the instructions allow.";
    }

    /** A display name fit for a one-paragraph prompt: control characters dropped, whitespace collapsed, capped. */
    private static String oneLineName(String name) {
        StringBuilder out = new StringBuilder(Math.min(name.length(), 80));
        for (int i = 0; i < name.length() && out.length() < 80; i++) {
            char c = name.charAt(i);
            if (Character.isISOControl(c) || Character.isWhitespace(c)) {
                if (!out.isEmpty() && out.charAt(out.length() - 1) != ' ') {
                    out.append(' ');
                }
            } else if (c != '"') {
                out.append(c);
            }
        }
        return out.toString().strip();
    }

    // ---- stopping ------------------------------------------------------------

    /**
     * Removes the row of every babysitter watching {@code watchedId}, with
     * its agent and console: a babysitter whose watched session is gone has
     * nothing to watch and, nested or hidden as it now is, nowhere to be
     * shown. Its pairing leaves with its own row's cascade; one a refused
     * delete left behind still leaves with {@code sessionId}'s own cascade
     * below. Best-effort: a failure is logged and the other babysitters go
     * on.
     */
    void forgetBabysittersOf(ManagedSessionId watchedId) {
        for (BabysitPairing pairing : stateStore.get().state().pairings()) {
            if (pairing.watchedId().equals(watchedId)) {
                forgetBabysitterRow(pairing.babysitterId(), " of the forgotten session " + watchedId);
            }
        }
    }

    /**
     * The human's Stop Babysitting: ends the active engagement {@code
     * sessionId} takes part in, on either side -- the watched session or its
     * babysitter. One store transform re-resolves the active pairing in the
     * state it transforms and sets it {@link BabysitState#STOPPED}; then
     * the change is published and the babysitter's session is removed
     * outright ({@link #expireBabysitter}): with the engagement gone it has
     * nothing to watch, and it would only linger as a row the human had to
     * remove. Completes with the pairing as it was before the stop, or
     * empty when no active engagement involves {@code sessionId} (already
     * stopped, or never babysat) -- nothing is written or stopped then.
     */
    public CompletableFuture<Optional<BabysitPairing>> stopBabysitting(ManagedSessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        AtomicReference<BabysitPairing> stopped = new AtomicReference<>();
        return initialization
                .thenApplyAsync(unused -> {
                    stateStore.get().update(state -> {
                        Optional<BabysitPairing> active = activeEngagementOf(state, sessionId);
                        stopped.set(active.orElse(null));
                        return active.map(pairing -> BabysitStateTransforms.withPairingState(state,
                                pairing.babysitterId(), BabysitState.STOPPED)).orElse(state);
                    });
                    return stopped.get();
                }, executor)
                .thenApply(pairing -> {
                    if (pairing == null) {
                        return Optional.<BabysitPairing>empty();
                    }
                    DrydockSessionsListener.publishChanged();
                    expireBabysitter(pairing);
                    return Optional.of(pairing);
                });
    }

    /**
     * Removes an ended engagement's babysitter session the way Done does:
     * {@code deleteSession} stops the agent, closes its console, removes
     * the row and -- by the delete cascade -- the stopped pairing. The
     * detached worktree stays, removable like any session's. A babysitter
     * still launching cannot be removed yet (the removal claim is taken);
     * when the launch settles, its own cancellation path
     * ({@code stopIfCancelled}, reading the already-inactive pairing)
     * stops the agent. Fire-and-forget: a failure is logged.
     */
    private void expireBabysitter(BabysitPairing pairing) {
        forgetBabysitterRow(pairing.babysitterId(), " whose engagement was stopped");
    }

    /**
     * Fire-and-forget removal of {@code babysitter}'s session row, agent
     * and console with it. A missing row is nothing to remove; a refused
     * or failed delete is logged and left to its own path or the human.
     */
    private void forgetBabysitterRow(ManagedSessionId babysitter, String why) {
        if (host.sessionIn(stateStore.get().state(), babysitter) == null) {
            return;
        }
        host.deleteSession(babysitter).handle((ignored, failure) -> {
            if (failure != null) {
                LOG.log(Level.WARNING, () -> "Could not remove the babysitter " + babysitter + why
                        + ": " + host.unwrapFailure(failure));
            }
            return null;
        });
    }

    /** Pure: the active (not STOPPED) pairing {@code sessionId} is the babysitter or the watched session of. */
    static Optional<BabysitPairing> activeEngagementOf(ApplicationState state, ManagedSessionId sessionId) {
        return state.pairings().stream()
                .filter(pairing -> pairing.state() != BabysitState.STOPPED && pairing.involves(sessionId))
                .findFirst();
    }

    // ---- the write guard -------------------------------------------------------

    /**
     * Whether {@code pairing}'s babysitter may write the PR branch {@code
     * prBranch} now (see {@link BabysitWriteGuard}): the watched session
     * must have no agent turn in flight and no launch, resume or removal of
     * it in flight -- the in-memory truth, never the persisted status,
     * which survives a crash as whatever it last was -- and, after a fresh
     * one-branch fetch in the main checkout, the remote tip must equal
     * {@code knownBase}, the commit the babysitter's worktree was checked out
     * at or last synced to. A live agent process alone is not busy: its
     * interactive TUI sits at its prompt for the session's whole life, and a
     * guard that read that as busy never let a single delta through. Liveness
     * is checked before the fetch (no network
     * round trip for a busy watched session) and again after it (the fetch
     * can take minutes). On the executor; never fails: git problems are a
     * {@link BabysitWriteGuard.Verdict.GitFailed}.
     */
    public CompletableFuture<BabysitWriteGuard.Verdict> babysitterMayWrite(BabysitPairing pairing, String prBranch,
                                                                           String knownBase) {
        Objects.requireNonNull(pairing, "pairing");
        Objects.requireNonNull(prBranch, "prBranch");
        Objects.requireNonNull(knownBase, "knownBase");
        return initialization.thenApplyAsync(unused -> {
            if (watchedTurnInFlight(pairing.watchedId())) {
                return new BabysitWriteGuard.Verdict.WatchedBusy();
            }
            Optional<Path> root = stateStore.get().state().repositories().stream()
                    .filter(repository -> repository.id().equals(pairing.repositoryId()))
                    .findFirst()
                    .map(Repository::root);
            if (root.isEmpty()) {
                return new BabysitWriteGuard.Verdict.GitFailed("The pull request's repository is no longer known");
            }
            RemoteBranchTip tip;
            try {
                tip = babysitGit.remoteTip(root.get(), prBranch);
            } catch (GitException | IllegalArgumentException e) {
                return new BabysitWriteGuard.Verdict.GitFailed(e.getMessage() == null ? e.toString() : e.getMessage());
            }
            if (watchedTurnInFlight(pairing.watchedId())) {
                return new BabysitWriteGuard.Verdict.WatchedBusy();
            }
            return BabysitWriteGuard.verdictFor(tip, knownBase);
        }, executor);
    }

    /**
     * A launch, resume or removal of the watched session in flight, or its
     * agent reported mid-turn ({@link SessionActivity#BUSY}): the only two
     * things a babysitter's write could race. See {@link #babysitterMayWrite}.
     */
    private boolean watchedTurnInFlight(ManagedSessionId watchedId) {
        if (claims.isClaimed(watchedId)) {
            return true;
        }
        return watchedActivity.apply(watchedId).filter(a -> a == SessionActivity.BUSY).isPresent();
    }
}
