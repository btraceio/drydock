package app.drydock.intellij.tasks;

import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitProblem;
import app.drydock.babysit.BabysitState;
import app.drydock.babysit.Escalation;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedSessionId;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A session's part in a babysitting engagement, as every babysitting surface
 * shows it -- the inbox row, the console strip, the tab popup and the
 * escalation balloon -- decided in this one place from {@link
 * ApplicationState#pairings()} and {@link ApplicationState#escalations()}.
 * Pure: no I/O, no IDE type; the only ambient read is the formatting zone
 * of {@link #since} (the "waiting since" clock time). Carried on {@link
 * TaskNode.TaskRow}
 * by the tree rebuild (which every {@code publishChanged} triggers), never
 * looked up while painting.
 *
 * <p>A {@link Role#BABYSITTER} carries its own pairing even once it is
 * {@link BabysitState#STOPPED} (a babysitter is created for one engagement,
 * so its pairing is its history; expiry normally removes the session when
 * the engagement ends, so a stopped row only lingers when that removal was
 * refused) and shows "stopped"; a {@link Role#WATCHED} session carries only
 * an active pairing -- a watched session whose engagement ended is an
 * ordinary session again. {@link #escalation}
 * is the latest unresolved escalation the ACTIVE pairing's babysitter raised
 * for its watched session; none once the engagement stops, so ending an
 * engagement clears its badge without rewriting the escalation history.</p>
 */
public record SessionBabysit(Role role, BabysitPairing pairing, Optional<Escalation> escalation,
                             Optional<BabysitProblem> problem) {

    /** How long an escalation's message may run in a tooltip, a strip chip or a balloon. */
    public static final int SUMMARY_LIMIT = 120;

    /** The clock time an open escalation has been waiting since, on the chip and the tooltip. */
    private static final DateTimeFormatter SINCE = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());

    /** Which side of the pairing the session is. */
    public enum Role { BABYSITTER, WATCHED }

    public SessionBabysit {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(pairing, "pairing");
        Objects.requireNonNull(escalation, "escalation");
        Objects.requireNonNull(problem, "problem");
        if (role == Role.WATCHED && pairing.state() == BabysitState.STOPPED) {
            throw new IllegalArgumentException("a watched session carries only an active pairing");
        }
    }

    /** Convenience constructor with no live monitor problem. */
    public SessionBabysit(Role role, BabysitPairing pairing, Optional<Escalation> escalation) {
        this(role, pairing, escalation, Optional.empty());
    }

    /** Whether the engagement is still on (not {@link BabysitState#STOPPED}). */
    public boolean active() {
        return pairing.state() != BabysitState.STOPPED;
    }

    /** Whether the active engagement currently has a live poll or delivery problem. */
    public boolean hasProblem() {
        return active() && problem.isPresent();
    }

    /** The session on the other side: the watched session of a babysitter, the babysitter of a watched one. */
    public ManagedSessionId counterpart() {
        return role == Role.BABYSITTER ? pairing.watchedId() : pairing.babysitterId();
    }

    /**
     * Whether the human is needed: the active engagement is ESCALATED, or
     * an unresolved escalation of it stands. The watched row then goes to
     * Needs you and wears the attention badge.
     */
    public boolean needsHuman() {
        return active() && (escalation.isPresent() || pairing.state() == BabysitState.ESCALATED);
    }

    /**
     * Pure. Every session's part, keyed by session id: each pairing's
     * babysitter (its active pairing first, else its last one), and each
     * active pairing's watched session. A session that is somehow both
     * keeps its babysitter part -- the start refuses a babysitter as a
     * watched session, so this is only a guard.
     */
    public static Map<ManagedSessionId, SessionBabysit> join(List<BabysitPairing> pairings,
                                                             List<Escalation> escalations) {
        return join(pairings, escalations, Map.of());
    }

    /** Pure. As {@link #join(List, List)}, also joining live monitor {@code problems} keyed by babysitter id. */
    public static Map<ManagedSessionId, SessionBabysit> join(List<BabysitPairing> pairings,
                                                             List<Escalation> escalations,
                                                             Map<ManagedSessionId, BabysitProblem> problems) {
        if (pairings.isEmpty()) {
            return Map.of();
        }
        Map<ManagedSessionId, BabysitPairing> byBabysitter = new HashMap<>();
        Map<ManagedSessionId, BabysitPairing> byWatched = new HashMap<>();
        for (BabysitPairing pairing : pairings) {
            boolean active = pairing.state() != BabysitState.STOPPED;
            BabysitPairing known = byBabysitter.get(pairing.babysitterId());
            if (known == null || active || known.state() == BabysitState.STOPPED) {
                byBabysitter.put(pairing.babysitterId(), pairing);
            }
            if (active) {
                byWatched.put(pairing.watchedId(), pairing);
            }
        }
        Map<ManagedSessionId, SessionBabysit> out = new HashMap<>();
        byWatched.forEach((watched, pairing) ->
                out.put(watched, new SessionBabysit(Role.WATCHED, pairing, latestOpen(pairing, escalations),
                        liveProblem(pairing, problems))));
        byBabysitter.forEach((babysitter, pairing) ->
                out.put(babysitter, new SessionBabysit(Role.BABYSITTER, pairing, latestOpen(pairing, escalations),
                        liveProblem(pairing, problems))));
        return Map.copyOf(out);
    }

    /** Pure. {@code sessionId}'s part in {@code state}, the same answer {@link #join} gives for it. */
    public static Optional<SessionBabysit> of(ApplicationState state, ManagedSessionId sessionId) {
        return of(state, sessionId, Map.of());
    }

    /** Pure. As {@link #of(ApplicationState, ManagedSessionId)}, also carrying live monitor {@code problems}. */
    public static Optional<SessionBabysit> of(ApplicationState state, ManagedSessionId sessionId,
                                              Map<ManagedSessionId, BabysitProblem> problems) {
        Objects.requireNonNull(sessionId, "sessionId");
        BabysitPairing asBabysitter = null;
        BabysitPairing asWatched = null;
        for (BabysitPairing pairing : state.pairings()) {
            boolean active = pairing.state() != BabysitState.STOPPED;
            if (pairing.babysitterId().equals(sessionId)
                    && (asBabysitter == null || active || asBabysitter.state() == BabysitState.STOPPED)) {
                asBabysitter = pairing;
            }
            if (active && pairing.watchedId().equals(sessionId)) {
                asWatched = pairing;
            }
        }
        if (asBabysitter != null) {
            return Optional.of(new SessionBabysit(Role.BABYSITTER, asBabysitter,
                    latestOpen(asBabysitter, state.escalations()), liveProblem(asBabysitter, problems)));
        }
        return asWatched == null ? Optional.empty()
                : Optional.of(new SessionBabysit(Role.WATCHED, asWatched,
                        latestOpen(asWatched, state.escalations()), liveProblem(asWatched, problems)));
    }

    private static Optional<BabysitProblem> liveProblem(BabysitPairing pairing,
                                                        Map<ManagedSessionId, BabysitProblem> problems) {
        if (pairing.state() == BabysitState.STOPPED || problems == null || problems.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(problems.get(pairing.babysitterId()));
    }

    /**
     * The latest (list order is append order) unresolved escalation the
     * pairing's babysitter raised for its watched session and PR; none for a
     * stopped pairing.
     */
    private static Optional<Escalation> latestOpen(BabysitPairing pairing, List<Escalation> escalations) {
        if (pairing.state() == BabysitState.STOPPED) {
            return Optional.empty();
        }
        Escalation latest = null;
        for (Escalation escalation : escalations) {
            if (!escalation.resolved() && escalation.babysitterId().equals(pairing.babysitterId())
                    && escalation.watchedId().equals(pairing.watchedId())
                    && escalation.prNumber() == pairing.prNumber()) {
                latest = escalation;
            }
        }
        return Optional.ofNullable(latest);
    }

    /** Pure. The engagement state's one word: {@code watching}, {@code acting}, {@code escalated}, {@code suspended}, {@code stopped}. */
    public static String stateWord(BabysitState state) {
        return switch (state) {
            case WATCHING -> "watching";
            case ACTING -> "acting";
            case ESCALATED -> "escalated";
            case SUSPENDED -> "suspended";
            case STOPPED -> "stopped";
        };
    }

    /**
     * Pure modulo the formatting zone. The clock time {@code at} shows as on
     * this machine: the "waiting since" the escalation surfaces carry.
     */
    public static String since(Instant at) {
        return SINCE.format(at);
    }

    /**
     * Pure. The row's (and the strip's) engagement chip: a babysitter's
     * {@code watching #12}, a watched session's {@code babysat · watching},
     * or {@code babysat · error}/{@code babysat · paused} when monitoring or
     * delivery is currently failing. An open escalation adds the clock time
     * it has been waiting since, so "escalated forever" reads as what it is:
     * a delivery waiting for the watched agent to be ready.
     */
    public String chipText() {
        String word = hasProblem() ? problem.get().stateWord() : stateWord(pairing.state());
        String chip = role == Role.BABYSITTER ? word + " #" + pairing.prNumber() : "babysat · " + word;
        return escalation.isEmpty() ? chip : chip + " · since " + since(escalation.get().createdAt());
    }

    /**
     * Pure. The hover sentence: which side, which PR, the engagement state,
     * any live poll/delivery problem, and, when one stands, the latest
     * unresolved escalation's message (one line, capped).
     */
    public String tooltipText() {
        String word = hasProblem() ? problem.get().stateWord() : stateWord(pairing.state());
        StringBuilder text = new StringBuilder(role == Role.BABYSITTER
                ? "Babysitter of PR #" + pairing.prNumber() + " (" + word + ")"
                : "PR #" + pairing.prNumber() + " is babysat (" + word + ")");
        if (hasProblem()) {
            text.append(" · ").append(problem.get().stateWord()).append(": ")
                    .append(summary(problem.get().message()));
        }
        escalation.ifPresent(found -> text.append(" · escalated: ").append(summary(found.message()))
                .append(" · waiting since ").append(since(found.createdAt())));
        return text.toString();
    }

    /** Pure. {@link #summary(String, int)} at {@link #SUMMARY_LIMIT}. */
    public static String summary(String message) {
        return summary(message, SUMMARY_LIMIT);
    }

    /**
     * Pure. An agent-written message fit for one UI line: its first
     * non-blank line, control characters as spaces, runs of whitespace
     * collapsed, capped at {@code limit} code points with a trailing
     * ellipsis. The text stays untrusted: HTML surfaces still escape it.
     */
    public static String summary(String message, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be positive: " + limit);
        }
        String line = "";
        for (String candidate : (message == null ? "" : message).split("\\R")) {
            if (!candidate.isBlank()) {
                line = candidate;
                break;
            }
        }
        StringBuilder out = new StringBuilder(Math.min(line.length(), limit + 1));
        int codePoints = 0;
        boolean truncated = false;
        for (int i = 0; i < line.length(); ) {
            int at = i;
            int c = line.codePointAt(i);
            i += Character.charCount(c);
            boolean space = Character.isISOControl(c) || Character.isWhitespace(c);
            if (space && (out.isEmpty() || out.charAt(out.length() - 1) == ' ')) {
                continue;
            }
            if (codePoints == limit) {
                truncated = !line.substring(at).isBlank();
                break;
            }
            out.appendCodePoint(space ? ' ' : c);
            codePoints++;
        }
        String flat = out.toString().strip();
        return truncated ? flat + "…" : flat;
    }
}
