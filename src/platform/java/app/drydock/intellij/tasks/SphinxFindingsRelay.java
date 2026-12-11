package app.drydock.intellij.tasks;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.SessionActivity;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.agent.AgentExecutionRegistry;
import app.drydock.intellij.agent.PromptOutcome;
import app.drydock.intellij.agent.SessionActivityListener;
import app.drydock.intellij.review.ReviewBackend;
import app.drydock.review.ReviewScope;

/**
 * Brings a Sphinx review's findings into Drydock. The review's own prompt is the bare
 * {@code /sphinx review … --report --json} line, since anything appended would reach Sphinx as
 * arguments; so once that turn ends, this sends the session one more prompt: post every finding
 * of the report through {@code review_finding} with {@code source: "sphinx"}, against the
 * session's review scope. The workbench then shows them inline and in its queue, as Sphinx's.
 *
 * <p>That scope is the session's own checkout scope ({@link #scopeFor}), the one scope the
 * session is bound to and so may post into. A launch opens the workbench on exactly this scope,
 * and opens none when it does not resolve: left to its own resolution, a window that records a
 * pull request intent prefers that PR's pinned scope, which an earlier review's session holds,
 * and the findings would land where the workbench does not look.</p>
 *
 * <p>Armed per session by {@link #arm} when the Sphinx command is sent. The follow-up goes out on
 * the first IDLE after the session was seen BUSY, so a session still starting up, which reports
 * no activity yet, never receives it early. A waiting-for-a-human state (a permission prompt)
 * does not count as the turn's end. An agent that exits first disarms it. Registered as an
 * application listener on {@link SessionActivityListener}; events arrive on the monitor's
 * thread, and the scope resolution and the PTY write run on the plugin executor.</p>
 */
public final class SphinxFindingsRelay implements SessionActivityListener {

    private static final Logger LOG = System.getLogger(SphinxFindingsRelay.class.getName());

    /** How long the scope may take to resolve before the follow-up is given up. */
    private static final long SCOPE_WAIT_SECONDS = 30;

    /** Armed sessions: whether each has been seen BUSY since it was armed. */
    private static final Map<ManagedSessionId, Boolean> ARMED = new ConcurrentHashMap<>();

    /** What an activity report means for an armed session. */
    enum Step { WAIT, SEEN_BUSY, SEND, DISARM }

    /**
     * Arms the follow-up for {@code session}'s Sphinx review; a re-arm starts over. A session
     * already BUSY counts as seen at work: a launch whose prompt rode the spawn can be working
     * before the launch reports back. Any thread.
     */
    public static void arm(ManagedSessionId session) {
        Objects.requireNonNull(session, "session");
        boolean busy = DrydockPluginService.getInstance().activityMonitor().current(session)
                .filter(SessionActivity.BUSY::equals).isPresent();
        ARMED.put(session, busy);
    }

    /** Drops a pending follow-up, as when the Sphinx command could not be sent. Any thread. */
    public static void disarm(ManagedSessionId session) {
        ARMED.remove(session);
    }

    /** Whether {@code session} has a follow-up pending; for tests. */
    static boolean armed(ManagedSessionId session) {
        return ARMED.containsKey(session);
    }

    /**
     * Pure: the step {@code activity} means for a session armed and {@code seenBusy}. The turn
     * ends at IDLE (or the idle-past-the-delay variant) after work; an exit (no live signal) after
     * work disarms; nothing before the first BUSY counts.
     */
    static Step step(boolean seenBusy, Optional<SessionActivity> activity) {
        SessionActivity now = activity.orElse(SessionActivity.UNKNOWN);
        return switch (now) {
            case BUSY -> seenBusy ? Step.WAIT : Step.SEEN_BUSY;
            case IDLE, IDLE_ATTENTION -> seenBusy ? Step.SEND : Step.WAIT;
            case UNKNOWN -> seenBusy ? Step.DISARM : Step.WAIT;
            case NEEDS_ATTENTION -> Step.WAIT;
        };
    }

    /**
     * The follow-up prompt for {@code scopeId} (pure). One line: the terminal submits at a line
     * break. It names the scope, the tool, the source tag and the severities Drydock accepts, and
     * keeps the agent from adding findings of its own or touching files.
     */
    static String followUp(String scopeId) {
        return "Bring the Sphinx review's findings into Drydock: once its report is complete, call review_scope"
                + " with scopeId " + scopeId + " for the line keys, then one review_finding call on that scope"
                + " with an entry per finding in the report: a stable id, source \"sphinx\", severity blocking,"
                + " deviation, question or nit, confidence high, medium or unsure, the finding's title and body,"
                + " and an anchor on the changed lines it names (leave anchor out for a finding about the whole"
                + " change). Copy only Sphinx's findings, add none of your own, and change no files. If the report"
                + " is not finished yet, say so and stop.";
    }

    /**
     * The scope {@code session}'s Sphinx findings are posted into: its checkout's scope, bound to
     * it. Blocks for at most {@link #SCOPE_WAIT_SECONDS}; empty, with a warning, when the review
     * service is not ready or the scope does not resolve. Never throws. Background thread.
     */
    public static Optional<ReviewScope> scopeFor(ManagedAgentSession session) {
        Objects.requireNonNull(session, "session");
        return awaitScope(String.valueOf(session.id()), () -> DrydockPluginService.getInstance().reviewBackend()
                        .filter(ReviewBackend::ready)
                        .map(backend -> resolving(backend, session)),
                SCOPE_WAIT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * {@link #scopeFor} over its one dependency: {@code resolving} answers the resolution in
     * flight, or empty when the review service is not ready. Every failure -- the lookup itself
     * throwing (the plugin service going away at shutdown), the resolution failing or outlasting
     * {@code timeout}, an interrupt -- is logged and answers empty; nothing escapes. Blocking.
     */
    static <T> Optional<T> awaitScope(String subject, Supplier<Optional<CompletableFuture<T>>> resolving,
                                      long timeout, TimeUnit unit) {
        try {
            Optional<CompletableFuture<T>> inFlight = resolving.get();
            if (inFlight.isEmpty()) {
                LOG.log(Level.WARNING, "No review scope for the Sphinx review of {0}: the review service is not ready",
                        subject);
                return Optional.empty();
            }
            return Optional.of(inFlight.get().get(timeout, unit));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.log(Level.WARNING, "No review scope for the Sphinx review of {0}: interrupted while resolving it",
                    subject);
            return Optional.empty();
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            LOG.log(Level.WARNING, "No review scope for the Sphinx review of " + subject, e);
            return Optional.empty();
        }
    }

    /** The one resolution both the follow-up and the launch's workbench use. */
    private static CompletableFuture<ReviewScope> resolving(ReviewBackend backend, ManagedAgentSession session) {
        return backend.scopeResolver().resolve(session);
    }

    @Override
    public void activityChanged(ManagedSessionId sessionId, Optional<SessionActivity> activity) {
        Boolean seenBusy = ARMED.get(sessionId);
        if (seenBusy == null) {
            return;
        }
        switch (step(seenBusy, activity)) {
            case WAIT -> { }
            case SEEN_BUSY -> ARMED.replace(sessionId, false, true);
            case DISARM -> ARMED.remove(sessionId);
            case SEND -> {
                if (ARMED.remove(sessionId) != null) {
                    DrydockPluginService plugin = DrydockPluginService.getInstance();
                    plugin.executor().execute(() -> send(plugin, sessionId));
                }
            }
        }
    }

    /** Background: resolves the session's scope and submits the follow-up; failures are logged. */
    private static void send(DrydockPluginService plugin, ManagedSessionId sessionId) {
        try {
            Optional<ManagedAgentSession> session = plugin.stateStore().state().sessions().stream()
                    .filter(candidate -> candidate.id().equals(sessionId)).findFirst();
            Optional<ReviewBackend> backend = plugin.reviewBackend().filter(ReviewBackend::ready);
            if (session.isEmpty() || backend.isEmpty()) {
                LOG.log(Level.WARNING, "Sphinx findings were not requested from {0}: {1}", sessionId,
                        session.isEmpty() ? "the session is gone" : "the review service is not ready");
                return;
            }
            ReviewScope scope = resolving(backend.get(), session.get()).get(SCOPE_WAIT_SECONDS, TimeUnit.SECONDS);
            PromptOutcome outcome = AgentExecutionRegistry.getInstance().submitPrompt(sessionId, followUp(scope.id()));
            if (outcome != PromptOutcome.DELIVERED) {
                LOG.log(Level.WARNING, "Sphinx findings were not requested from {0}: {1}", sessionId, outcome);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Sphinx findings were not requested from " + sessionId, e);
        }
    }
}
