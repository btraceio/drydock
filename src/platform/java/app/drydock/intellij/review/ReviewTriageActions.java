package app.drydock.intellij.review;

import app.drydock.domain.ManagedSessionId;
import app.drydock.intellij.agent.PromptOutcome;
import app.drydock.review.AnnotationStatus;
import app.drydock.review.AnnotationStore;
import app.drydock.review.FindingsPrompt;
import app.drydock.review.FixTarget;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.ReviewInstructions;
import app.drydock.review.ReviewScope;
import app.drydock.review.Severity;
import app.drydock.review.Triage;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * The write side of findings triage (spec P3, AC2–AC4): Confirm, Dismiss,
 * Undo, human comments and ask-the-agent-to-fix, plus Post to PR
 * ({@link #requestPost}) and Delete ({@link #delete}) for the reviewer's own
 * comments, all asynchronous over an
 * injected {@link AnnotationStore}, executor, clock and prompt submitter.
 *
 * <p>Every store mutation and every prompt submission runs on the injected
 * executor (the spec's threading table); nothing here touches Swing or the
 * EDT, so the same instance serves tests headlessly. Each operation returns
 * a future carrying a typed outcome -- never a boolean that could pretend a
 * failure was a success -- and a failed operation completes the future
 * exceptionally instead of reporting a made-up result. A store used after
 * {@link AnnotationStore#close()} refuses loudly: the background save
 * executor is gone, so the mutation surfaces as a
 * {@link java.util.concurrent.RejectedExecutionException} on the future.</p>
 *
 * <p>The triage semantics: Confirm
 * promotes {@code postToPr} only on the transition into CONFIRMED (see
 * {@link #confirmedForPosting}) and never moves a confirmed finding's lane,
 * which {@link #requestFix}, {@link #requestPost} and {@link #route} do; a
 * comment is a
 * {@code Message(author="You")} appended to the finding's thread, and only
 * a {@link PromptOutcome#DELIVERED} hand-off marks findings
 * {@link AnnotationStatus#SENT} -- only a written prompt counts.</p>
 */
public final class ReviewTriageActions {

    private final AnnotationStore store;
    private final Executor executor;
    private final BiFunction<ManagedSessionId, String, PromptOutcome> promptSubmitter;
    private final Clock clock;

    public ReviewTriageActions(AnnotationStore store, Executor executor,
                               BiFunction<ManagedSessionId, String, PromptOutcome> promptSubmitter,
                               Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.promptSubmitter = Objects.requireNonNull(promptSubmitter, "promptSubmitter");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- triage (AC2) --------------------------------------------------------

    /**
     * Confirms a finding: triage CONFIRMED, promoting {@code postToPr} when
     * this is the transition into CONFIRMED (a reconfirm can never undo a
     * later explicit opt-out -- {@link #confirmedForPosting}).
     */
    public CompletableFuture<Optional<ReviewAnnotation>> confirm(ReviewAnnotation.Key key) {
        return setTriage(key, Triage.CONFIRMED);
    }

    /**
     * Asks the session to fix a finding (spec §7 "Request fix"): triage
     * CONFIRMED with {@code postToPr} false, whatever it was, because the
     * decision goes to the session lane, not to the pull request.
     */
    public CompletableFuture<Optional<ReviewAnnotation>> requestFix(ReviewAnnotation.Key key) {
        Objects.requireNonNull(key, "key");
        return onExecutor(() -> store.mutate(key, current ->
                current.withTriage(Triage.CONFIRMED).withPostToPr(false)));
    }

    /**
     * Post to PR, offered on the reviewer's own comment: triage CONFIRMED with
     * {@code postToPr} true, whatever it was -- unlike {@link #confirm}, which
     * never moves an already-confirmed finding's lane. It does not check the
     * author; any finding that is no longer a {@linkplain #isDraft draft} is
     * left as it is ({@link #postedLane}).
     */
    public CompletableFuture<Optional<ReviewAnnotation>> requestPost(ReviewAnnotation.Key key) {
        Objects.requireNonNull(key, "key");
        return onExecutor(() -> store.mutate(key, ReviewTriageActions::postedLane));
    }

    /** {@code current} confirmed for the pull request while it is a {@linkplain #isDraft draft}; else unchanged (pure). */
    static ReviewAnnotation postedLane(ReviewAnnotation current) {
        return isDraft(current) ? current.withTriage(Triage.CONFIRMED).withPostToPr(true) : current;
    }

    /**
     * Whether {@code finding} has not left the review yet (pure): its status
     * is still OPEN and GitHub holds no comment for it. Posting marks a
     * finding SENT ({@code PrSubmission.recordPosted}) just as a session
     * hand-off does, and an agent's {@code review_resolve} marks it ADDRESSED
     * from either; a finding in any of those states has been read by someone
     * and its lane or existence is no longer the reviewer's to change.
     */
    static boolean isDraft(ReviewAnnotation finding) {
        return finding.status() == AnnotationStatus.OPEN && finding.github().isEmpty();
    }

    /**
     * Deletes the reviewer's own comment: removed from the store when it is
     * authored by "You" and still a {@linkplain #isDraft draft} ({@link #deletable}). The
     * future's value is the removed comment; empty when no finding lives under
     * {@code key} or it may not be deleted, and the store is left untouched.
     */
    public CompletableFuture<Optional<ReviewAnnotation>> delete(ReviewAnnotation.Key key) {
        Objects.requireNonNull(key, "key");
        return onExecutor(() -> {
            Optional<ReviewAnnotation> current = store.byKey(key).filter(ReviewTriageActions::deletable);
            current.ifPresent(found -> store.remove(key));
            return current;
        });
    }

    /**
     * Whether {@code finding} may be deleted or edited: the reviewer's own
     * comment, still a draft, with the message an edit rewrites -- a
     * comment's thread starts with its text, so an empty thread is no comment
     * the reviewer can edit (pure). The one gate for both: the Outbox's Edit
     * and Delete links, the editing composer, and the store writes.
     */
    static boolean deletable(ReviewAnnotation finding) {
        return "You".equals(finding.author()) && isDraft(finding) && !finding.thread().isEmpty();
    }

    /**
     * Thrown inside {@link #edit}'s store mutation to refuse it: the store
     * writes nothing for a throwing transform. Never escapes {@link #edit}.
     */
    private static final class NotEditable extends RuntimeException {
        NotEditable() {
            super(null, null, false, false);
        }
    }

    /**
     * Edits the reviewer's own comment: the first thread message's text is
     * replaced (re-dated), replies kept, and the severity in force becomes the
     * given one — base severity set, override cleared — when the finding is
     * {@linkplain #deletable deletable}. The future's value is the edited
     * comment; empty when no finding lives under {@code key} or it may not be
     * edited, and the store is left untouched. The gate is judged inside the
     * store's atomic mutation, on the finding it re-reads under its lock: a
     * check on an earlier read could be stale by the write (a send that
     * marked it SENT, a post, a delete-and-replace in between).
     */
    public CompletableFuture<Optional<ReviewAnnotation>> edit(ReviewAnnotation.Key key, String text,
                                                              Severity severity) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(text, "text");
        return onExecutor(() -> {
            try {
                return store.mutate(key, finding -> {
                    if (!deletable(finding)) {
                        throw new NotEditable();
                    }
                    return rewritten(finding, text, clock.instant())
                            .withSeverity(severity).withSeverityOverride(null);
                });
            } catch (NotEditable refused) {
                return Optional.empty();
            }
        });
    }

    /**
     * {@code finding}'s first message re-dated at {@code at} with {@code text};
     * replies kept (pure). Only for a {@linkplain #deletable deletable}
     * finding, whose thread is never empty.
     */
    private static ReviewAnnotation rewritten(ReviewAnnotation finding, String text, Instant at) {
        List<ReviewAnnotation.Message> thread = new ArrayList<>(finding.thread());
        thread.set(0, new ReviewAnnotation.Message(thread.get(0).author(), at, text));
        return finding.withThread(thread);
    }

    /**
     * Moves an Outbox item to one lane of a pull request review: {@code
     * postToPr} set to {@code toPr} -- the pull request when true, the session
     * when false. Unlike {@link #confirm}, an already-confirmed finding moves:
     * this is the human's explicit choice of lane, and a reviewer's own
     * comment is born confirmed. Only a finding still an Outbox item moves --
     * a CONFIRMED {@linkplain #isPendingDecision pending decision}; any other
     * is left as it is ({@link #movedTo}), because the store may have changed
     * since the item was drawn: a send that marked it SENT (moving it to the
     * PR then would post what the agent was already asked to fix), or an
     * Undo on the finding's card.
     */
    public CompletableFuture<Optional<ReviewAnnotation>> route(ReviewAnnotation.Key key, boolean toPr) {
        Objects.requireNonNull(key, "key");
        return onExecutor(() -> store.mutate(key, current -> movedTo(current, toPr)));
    }

    /** {@code current} in the lane {@code toPr} names, when it is still an Outbox item; else unchanged (pure). */
    static ReviewAnnotation movedTo(ReviewAnnotation current, boolean toPr) {
        return isPendingDecision(current) && current.triage() == Triage.CONFIRMED
                ? current.withPostToPr(toPr) : current;
    }

    /** Dismisses a finding: triage DISMISSED, every other field untouched. */
    public CompletableFuture<Optional<ReviewAnnotation>> dismiss(ReviewAnnotation.Key key) {
        return setTriage(key, Triage.DISMISSED);
    }

    /** Undoes a triage decision: back to PROPOSED, every other field untouched. */
    public CompletableFuture<Optional<ReviewAnnotation>> undo(ReviewAnnotation.Key key) {
        return setTriage(key, Triage.PROPOSED);
    }

    /**
     * Sets a finding's triage on the executor. The future's value is the
     * updated finding, empty when no finding lives under {@code key} (the
     * store dropped it, or the caller held a stale card).
     */
    private CompletableFuture<Optional<ReviewAnnotation>> setTriage(ReviewAnnotation.Key key,
                                                                   Triage triage) {
        Objects.requireNonNull(key, "key");
        return onExecutor(() -> store.mutate(key, current -> confirmedForPosting(current, triage)));
    }

    /**
     * Only the transition into CONFIRMED promotes {@code postToPr} from
     * false, because a vouched-for finding that silently drops out of the
     * posted review was the complaint the default fixes -- while a redundant
     * confirm of an already-confirmed finding must not silently undo the
     * human's later opt-out. Static and pure so the rule is testable without
     * a workspace.
     */
    static ReviewAnnotation confirmedForPosting(ReviewAnnotation current, Triage triage) {
        ReviewAnnotation next = current.withTriage(triage);
        if (triage != Triage.CONFIRMED || current.triage() == Triage.CONFIRMED || current.postToPr()) {
            return next;
        }
        return next.withPostToPr(true);
    }

    // ---- comments (AC3) ------------------------------------------------------

    /**
     * The outcome of a comment submission: what the caller must surface, not
     * a boolean. {@code finding} is the updated annotation for
     * {@link State#APPENDED} and {@code null} otherwise. The compact
     * constructor enforces the pairing directly: a null state, a missing
     * finding on APPENDED or a stray finding on BLANK/MISSING is a
     * programming error, not an outcome.
     */
    public record CommentOutcome(State state, ReviewAnnotation finding) {

        public CommentOutcome {
            Objects.requireNonNull(state, "state");
            if ((state == State.APPENDED) != (finding != null)) {
                throw new IllegalArgumentException(
                        "finding must be present exactly when the comment was APPENDED, "
                                + "not " + state);
            }
        }

        /** What became of the comment. */
        public enum State {
            /** Appended to the thread; {@code finding} carries the result. */
            APPENDED,
            /** Blank input; nothing was written and nothing needs surfacing. */
            BLANK,
            /** No finding under the key; the card was stale. */
            MISSING
        }

        static CommentOutcome appended(ReviewAnnotation finding) {
            return new CommentOutcome(State.APPENDED, Objects.requireNonNull(finding, "finding"));
        }

        static CommentOutcome blank() {
            return new CommentOutcome(State.BLANK, null);
        }

        static CommentOutcome missing() {
            return new CommentOutcome(State.MISSING, null);
        }
    }

    /**
     * Appends the human's comment as {@code Message(author="You")} stamped
     * with the injected clock's now. Blank input is rejected without a
     * mutation; the future completes with {@link CommentOutcome.State#BLANK}.
     */
    public CompletableFuture<CommentOutcome> comment(ReviewAnnotation.Key key, String text) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(text, "text");
        if (text.isBlank()) {
            return CompletableFuture.completedFuture(CommentOutcome.blank());
        }
        return onExecutor(() -> store.mutate(key, current ->
                        current.withReply(new ReviewAnnotation.Message("You", clock.instant(), text)))
                .map(CommentOutcome::appended)
                .orElseGet(CommentOutcome::missing));
    }

    // ---- challenge (spec §7) --------------------------------------------------

    /**
     * The outcome of a challenge. {@code finding} is the finding with the
     * reviewer's message appended for DELIVERED, REFUSED and FAILED (the
     * message is kept when the prompt could not be delivered), and
     * {@code null} for BLANK, NO_SESSION and MISSING, which write nothing.
     */
    public record ChallengeOutcome(State state, ReviewAnnotation finding) {

        public enum State { DELIVERED, BLANK, NO_SESSION, MISSING, REFUSED, FAILED }

        public ChallengeOutcome {
            Objects.requireNonNull(state, "state");
            boolean written = state == State.DELIVERED || state == State.REFUSED || state == State.FAILED;
            if (written != (finding != null)) {
                throw new IllegalArgumentException(state + " with finding " + finding);
            }
        }

        static ChallengeOutcome of(State state) {
            return new ChallengeOutcome(state, null);
        }
    }

    /**
     * Challenges a finding: appends the reviewer's message to its thread,
     * then asks the scope's bound session to answer it
     * ({@link ReviewInstructions#forFindingQuestion}); the answer arrives in
     * the thread through {@code review_answer}. Blank text, or a scope with
     * no bound session, is refused before anything is written.
     */
    public CompletableFuture<ChallengeOutcome> challenge(ReviewAnnotation.Key key, String text, ReviewScope scope) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(scope, "scope");
        if (text.isBlank()) {
            return CompletableFuture.completedFuture(ChallengeOutcome.of(ChallengeOutcome.State.BLANK));
        }
        Optional<ManagedSessionId> session = scope.sessionId();
        if (session.isEmpty()) {
            return CompletableFuture.completedFuture(ChallengeOutcome.of(ChallengeOutcome.State.NO_SESSION));
        }
        return onExecutor(() -> {
            Optional<ReviewAnnotation> replied = store.mutate(key, current ->
                    current.withReply(new ReviewAnnotation.Message("You", clock.instant(), text)));
            if (replied.isEmpty()) {
                return ChallengeOutcome.of(ChallengeOutcome.State.MISSING);
            }
            PromptOutcome outcome = promptSubmitter.apply(session.get(),
                    ReviewInstructions.forFindingQuestion(scope.id(), key.id()));
            return new ChallengeOutcome(switch (outcome) {
                case DELIVERED -> ChallengeOutcome.State.DELIVERED;
                case REFUSED -> ChallengeOutcome.State.REFUSED;
                case FAILED -> ChallengeOutcome.State.FAILED;
            }, replied.get());
        });
    }

    // ---- ask-to-fix (AC4) ----------------------------------------------------

    /**
     * The outcome of an ask-to-fix: a typed state, never a boolean. The
     * never-pretend rule -- a caller must be able to tell a human precisely
     * why nothing was sent. {@code findings} carries the SENT-marked
     * annotations for {@link State#DELIVERED} and is empty for every other
     * state; DELIVERED may itself be empty, because every handed-off finding
     * can disappear from the store before its SENT mutation lands. The
     * compact constructor enforces exactly that: a null state or list, or
     * findings on a non-DELIVERED state, is a programming error, not an
     * outcome. The list is defensively copied, so it is unmodifiable and
     * detached from whatever the caller passed in.
     */
    public record FixOutcome(State state, List<ReviewAnnotation> findings) {

        public FixOutcome {
            Objects.requireNonNull(state, "state");
            findings = List.copyOf(Objects.requireNonNull(findings, "findings"));
            if (state != State.DELIVERED && !findings.isEmpty()) {
                throw new IllegalArgumentException(
                        "only DELIVERED carries findings, not " + state);
            }
        }

        /** What became of the ask. */
        public enum State {
            /** The prompt was written to the session; findings are now SENT. */
            DELIVERED,
            /** The scope has no bound session; nothing could be sent. */
            NO_SESSION,
            /** Nothing to hand over; refused before a prompt was built. */
            EMPTY,
            /** The session refused; nothing was written, nothing marked. */
            REFUSED,
            /** The write failed; the prompt was probably not received. */
            FAILED
        }

        static FixOutcome delivered(List<ReviewAnnotation> findings) {
            return new FixOutcome(State.DELIVERED, findings);
        }

        static FixOutcome of(State state) {
            return new FixOutcome(state, List.of());
        }
    }

    /**
     * Sends the scope's batched decisions to its bound agent in ONE prompt:
     * every unresolved, decided, not-yet-sent finding ({@link #forSession}:
     * in a pull request review, not the ones meant for the PR) -- the CONFIRMED ones
     * as the fix list (each carrying the reviewer's last comment), the
     * DISMISSED ones as an explicit no-action list -- through the shared
     * {@link FindingsPrompt#forDecisions} bytes (never forked text),
     * submitted on the executor. One hand-off per review round, never one
     * prompt per click. Every included finding becomes {@link
     * AnnotationStatus#SENT} only when the submitter answers {@link
     * PromptOutcome#DELIVERED} -- REFUSED, FAILED, a missing bound session
     * and an empty batch are distinct outcomes that mark nothing, so a
     * refused send can simply be retried. A submitter that throws completes
     * the future exceptionally; nothing is marked either way.
     */
    /**
     * Whether {@code finding} is a pending decision: unresolved, decided
     * (CONFIRMED or DISMISSED) and not yet carried by a hand-off: what
     * {@link #sendDecisions} includes. Pure read — any thread.
     */
    public static boolean isPendingDecision(ReviewAnnotation finding) {
        return !finding.resolved()
                && finding.triage() != Triage.PROPOSED
                && finding.status() != AnnotationStatus.SENT;
    }

    /**
     * Whether a pending decision goes to the session (pure): every one in a
     * local review; in a pull request review ({@code prMode}) every one but a
     * confirmed finding meant for the PR ({@code postToPr}), which the PR
     * lane submits instead. Dismissed findings always go, as the no-action
     * list. The one rule the outbox's session lane and {@link #sendDecisions}
     * share.
     */
    public static boolean forSession(ReviewAnnotation finding, boolean prMode) {
        return isPendingDecision(finding)
                && !(prMode && finding.triage() == Triage.CONFIRMED && finding.postToPr());
    }

    public CompletableFuture<FixOutcome> sendDecisions(ReviewScope scope, String subject) {
        return sendDecisions(scope, subject, FixTarget.SAME_BRANCH);
    }

    /**
     * As {@link #sendDecisions(ReviewScope, String)}, telling the agent
     * where the fixes land ({@link FindingsPrompt#forDecisions(String, List,
     * List, FixTarget)}).
     */
    public CompletableFuture<FixOutcome> sendDecisions(ReviewScope scope, String subject, FixTarget target) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(target, "target");
        Optional<ManagedSessionId> session = scope.sessionId();
        if (session.isEmpty()) {
            return CompletableFuture.completedFuture(FixOutcome.of(FixOutcome.State.NO_SESSION));
        }
        ManagedSessionId sessionId = session.get();
        return onExecutor(() -> {
            // Membership is read here, off the EDT, at send time: decisions
            // taken after the bar's last refresh are still included, and
            // already-SENT findings are never sent twice.
            boolean prMode = scope.pr().isPresent();
            List<ReviewAnnotation> decided = store.forScope(scope.id()).stream()
                    .filter(finding -> forSession(finding, prMode))
                    .toList();
            if (decided.isEmpty()) {
                // An empty hand-off is refused outright, before a prompt is
                // even built -- nothing sent, nothing marked.
                return FixOutcome.of(FixOutcome.State.EMPTY);
            }
            List<ReviewAnnotation> toFix = decided.stream()
                    .filter(finding -> finding.triage() == Triage.CONFIRMED).toList();
            List<ReviewAnnotation> dismissed = decided.stream()
                    .filter(finding -> finding.triage() == Triage.DISMISSED).toList();
            PromptOutcome outcome = promptSubmitter.apply(sessionId,
                    FindingsPrompt.forDecisions(subject, toFix, dismissed, target));
            return switch (outcome) {
                case DELIVERED -> {
                    List<ReviewAnnotation> sent = new ArrayList<>(decided.size());
                    for (ReviewAnnotation finding : decided) {
                        // A finding another writer removed mid-flight is
                        // skipped, not resurrected; the rest are still SENT.
                        store.mutate(finding.key(),
                                current -> current.withStatus(AnnotationStatus.SENT))
                                .ifPresent(sent::add);
                    }
                    yield FixOutcome.delivered(sent);
                }
                case REFUSED -> FixOutcome.of(FixOutcome.State.REFUSED);
                case FAILED -> FixOutcome.of(FixOutcome.State.FAILED);
            };
        });
    }

    // ---- execution ----------------------------------------------------------

    /**
     * Runs {@code work} on the injected executor and completes the future
     * with its result; a thrown failure completes the future exceptionally
     * instead of being swallowed into a made-up outcome.
     */
    private <T> CompletableFuture<T> onExecutor(Supplier<T> work) {
        CompletableFuture<T> future = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                future.complete(work.get());
            } catch (RuntimeException | Error e) {
                future.completeExceptionally(e);
            }
        });
        return future;
    }
}
