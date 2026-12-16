package app.drydock.intellij.review;

import app.drydock.domain.ManagedSessionId;
import app.drydock.intellij.agent.PromptOutcome;
import app.drydock.review.AnnotationStatus;
import app.drydock.review.AnnotationStore;
import app.drydock.review.Confidence;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.ReviewInstructions;
import app.drydock.review.ReviewScope;
import app.drydock.review.Severity;
import app.drydock.review.Triage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Headless T4 tests for the triage write side (AC2–AC4, AC8's off-EDT
 * contract): every transition, the post-to-PR promotion rule, persisted
 * comments, the exact fix prompt, every delivery outcome and the worker
 * thread the mutations ran on. The store is a real one over a temp file,
 * flushed wherever persistence is claimed.
 */
class ReviewTriageActionsTest {

    private static final Instant AT = Instant.parse("2026-10-03T10:00:00Z");
    private static final Instant NOW = Instant.parse("2026-10-25T12:00:00Z");
    private static final ManagedSessionId SESSION =
            ManagedSessionId.of("7cfda2b6-d909-4f3a-a1b2-000000000001");

    /** An executor that records which thread actually ran each command. */
    private static final class RecordingExecutor implements Executor {
        final List<Thread> threads = new CopyOnWriteArrayList<>();
        private final ExecutorService worker =
                Executors.newSingleThreadExecutor(r -> new Thread(r, "triage-test-worker"));

        @Override
        public void execute(Runnable command) {
            worker.execute(() -> {
                threads.add(Thread.currentThread());
                command.run();
            });
        }
    }

    @TempDir
    Path temp;

    private AnnotationStore store;
    private RecordingExecutor executor;
    private ReviewTriageActions actions;
    private final AtomicReference<ManagedSessionId> submittedSession = new AtomicReference<>();
    private final List<String> submittedPrompts = new CopyOnWriteArrayList<>();
    private final AtomicReference<PromptOutcome> submitAnswer =
            new AtomicReference<>(PromptOutcome.DELIVERED);

    @BeforeEach
    void setUp() {
        store = new AnnotationStore(temp.resolve("annotations.json"));
        executor = new RecordingExecutor();
        submittedSession.set(null);
        submittedPrompts.clear();
        submitAnswer.set(PromptOutcome.DELIVERED);
        actions = new ReviewTriageActions(store, executor,
                (session, prompt) -> {
                    submittedSession.set(session);
                    submittedPrompts.add(prompt);
                    return submitAnswer.get();
                },
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        // Only the disposal test closes the store; closing again would throw
        // from its already-shutdown save executor, and teardown must not race
        // @TempDir cleanup with a queued save either way.
        try {
            store.flushPendingSaves();
        } catch (RuntimeException expectedWhenClosed) {
            // already disposed by a test
        }
        try {
            store.close();
        } catch (RuntimeException expectedWhenClosed) {
            // already disposed by a test
        }
        executor.worker.shutdown();
    }

    // --- fixtures ------------------------------------------------------------

    private static ReviewAnnotation finding(String id, Triage triage, boolean postToPr) {
        return new ReviewAnnotation("rs_a", id, "src/Main.java", "n10", "n12",
                Severity.QUESTION, Confidence.HIGH, Optional.of("Title " + id), "Claude", AT,
                List.of(), Optional.empty(), Optional.empty(), List.of(),
                List.of(new ReviewAnnotation.Message("Claude", AT, "body of " + id)),
                Optional.empty(), AnnotationStatus.OPEN, Optional.empty(), postToPr,
                triage, Optional.empty());
    }

    private static ReviewScope scope(Optional<ManagedSessionId> session) {
        return new ReviewScope("rs_a", ReviewScope.Kind.WORKTREE, Path.of("/repo"),
                Optional.of(Path.of("/repo/.wt/a")), "base0", "head0",
                Optional.empty(), session, Optional.empty());
    }

    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new AssertionError("Future did not complete normally", e);
        }
    }

    private ReviewAnnotation stored(String id) {
        return store.byId("rs_a", id).orElseThrow();
    }

    // --- triage (AC2) --------------------------------------------------------

    @Test
    void confirmPromotesPostToPrOnTheTransitionIntoConfirmed() {
        store.upsert(finding("f1", Triage.PROPOSED, false));

        ReviewAnnotation confirmed = await(actions.confirm(new ReviewAnnotation.Key("rs_a", "f1")))
                .orElseThrow();

        assertEquals(Triage.CONFIRMED, confirmed.triage());
        assertTrue(confirmed.postToPr());
        assertEquals(Triage.CONFIRMED, stored("f1").triage());
        assertTrue(stored("f1").postToPr());
    }

    @Test
    void reconfirmCannotUndoALaterOptOut() {
        store.upsert(finding("f1", Triage.PROPOSED, false));
        await(actions.confirm(new ReviewAnnotation.Key("rs_a", "f1")));
        // The human opts out after confirming, as the margin's toggle allows.
        store.mutate(new ReviewAnnotation.Key("rs_a", "f1"),
                current -> current.withPostToPr(false));

        ReviewAnnotation reconfirmed = await(actions.confirm(new ReviewAnnotation.Key("rs_a", "f1")))
                .orElseThrow();

        assertEquals(Triage.CONFIRMED, reconfirmed.triage());
        assertFalse(reconfirmed.postToPr(), "a redundant confirm must not undo the opt-out");
        assertFalse(stored("f1").postToPr());
    }

    @Test
    void confirmOfAnAlreadyConfirmedFindingDoesNotPromote() {
        store.upsert(finding("f1", Triage.CONFIRMED, false));

        ReviewAnnotation confirmed = await(actions.confirm(new ReviewAnnotation.Key("rs_a", "f1")))
                .orElseThrow();

        assertEquals(Triage.CONFIRMED, confirmed.triage());
        assertFalse(confirmed.postToPr(), "only the transition into CONFIRMED promotes");
    }

    private static ReviewAnnotation ownComment(String id, boolean postToPr) {
        return ReviewAnnotation.human("rs_a", "src/Main.java", "n10", "n12",
                new ReviewAnnotation.Message("You", AT, "rename it")).withPostToPr(postToPr);
    }

    @Test
    void requestPostMovesAConfirmedCommentFromTheSessionLaneToThePullRequest() {
        ReviewAnnotation comment = ownComment("c1", false);
        store.upsert(comment);

        ReviewAnnotation moved = await(actions.requestPost(comment.key())).orElseThrow();

        assertEquals(Triage.CONFIRMED, moved.triage());
        assertTrue(moved.postToPr(), "unlike confirm, an already-confirmed comment changes lane");
        assertTrue(store.byKey(comment.key()).orElseThrow().postToPr());
    }

    @Test
    void requestPostLeavesACommentTheSessionAlreadyReceived() {
        ReviewAnnotation sent = ownComment("c1", false).withStatus(AnnotationStatus.SENT);
        store.upsert(sent);

        assertFalse(await(actions.requestPost(sent.key())).orElseThrow().postToPr());
    }

    /**
     * Posting marks a comment SENT with postToPr cleared (PrSubmission.recordPosted) and the
     * agent's review_resolve marks it ADDRESSED: neither may be posted again or deleted.
     */
    @Test
    void aCommentThatLeftIsNeitherPostedAgainNorDeleted() {
        ReviewAnnotation posted = ownComment("c1", false).withStatus(AnnotationStatus.SENT);
        ReviewAnnotation addressed = ownComment("c2", false).withStatus(AnnotationStatus.ADDRESSED);
        store.upsert(posted);
        store.upsert(addressed);

        assertFalse(await(actions.requestPost(addressed.key())).orElseThrow().postToPr(),
                "an addressed comment is not queued for a second post");
        assertTrue(await(actions.delete(posted.key())).isEmpty());
        assertTrue(await(actions.delete(addressed.key())).isEmpty());
        assertTrue(store.byKey(posted.key()).isPresent() && store.byKey(addressed.key()).isPresent());
    }

    @Test
    void requestPostLeavesACommentGitHubAlreadyHolds() {
        ReviewAnnotation onGitHub = ownComment("c1", false)
                .withGithub(new ReviewAnnotation.GitHubComment(7, "https://example.test/c/7", false));
        store.upsert(onGitHub);

        assertFalse(await(actions.requestPost(onGitHub.key())).orElseThrow().postToPr());
    }

    @Test
    void deleteRemovesOnlyTheReviewersOwnUnpostedComment() {
        ReviewAnnotation own = ownComment("c1", true);
        ReviewAnnotation posted = ownComment("c2", true)
                .withGithub(new ReviewAnnotation.GitHubComment(7, "https://example.test/c/7", false));
        ReviewAnnotation agents = finding("f1", Triage.PROPOSED, false);
        store.upsert(own);
        store.upsert(posted);
        store.upsert(agents);

        assertEquals(Optional.of(own), await(actions.delete(own.key())));
        assertTrue(store.byKey(own.key()).isEmpty());
        assertTrue(await(actions.delete(posted.key())).isEmpty(), "a posted comment lives on the pull request");
        assertTrue(store.byKey(posted.key()).isPresent());
        assertTrue(await(actions.delete(agents.key())).isEmpty(), "an agent's finding is triaged, not deleted");
        assertTrue(store.byKey(agents.key()).isPresent());
        assertTrue(await(actions.delete(own.key())).isEmpty(), "a second delete finds nothing");
    }

    @Test
    void editReplacesTheTextAndSeverityOfTheReviewersOwnDraftComment() {
        ReviewAnnotation comment = ownComment("c1", true).withReply(
                        new ReviewAnnotation.Message("Claude", AT, "the reply stays"))
                .withSeverityOverride(Severity.BLOCKING);
        store.upsert(comment);

        ReviewAnnotation edited = await(actions.edit(comment.key(), "renamed it", Severity.QUESTION)).orElseThrow();
        assertEquals(Optional.of(edited), store.byKey(comment.key()));
        assertEquals("renamed it", edited.thread().get(0).text());
        assertEquals(NOW, edited.thread().get(0).at(), "an edit re-dates the comment");
        assertEquals("You", edited.thread().get(0).author());
        assertEquals(Severity.QUESTION, edited.severity());
        assertTrue(edited.severityOverride().isEmpty(),
                "the composer prefills from the severity in force; saving makes the chip it");
        assertEquals(Severity.QUESTION, edited.effectiveSeverity());
        assertEquals(List.of(new ReviewAnnotation.Message("Claude", AT, "the reply stays")),
                edited.thread().subList(1, edited.thread().size()), "replies are kept");
        assertTrue(edited.postToPr(), "the lane is unchanged");
    }

    @Test
    void editLeavesAPostedCommentAndAnAgentFindingAlone() {
        ReviewAnnotation posted = ownComment("c1", true)
                .withGithub(new ReviewAnnotation.GitHubComment(7, "https://example.test/c/7", false));
        ReviewAnnotation agents = finding("f1", Triage.PROPOSED, false);
        store.upsert(posted);
        store.upsert(agents);

        assertTrue(await(actions.edit(posted.key(), "no", Severity.BLOCKING)).isEmpty(),
                "a posted comment lives on the pull request");
        assertTrue(await(actions.edit(agents.key(), "no", Severity.BLOCKING)).isEmpty(),
                "an agent's finding is triaged, not edited");
        assertEquals(posted, stored(posted.id()));
        assertEquals(agents, stored(agents.id()));
    }

    @Test
    void aCommentWithNoMessageIsNeitherEditedNorDeleted() {
        ReviewAnnotation empty = ownComment("c1", true).withThread(List.of());
        store.upsert(empty);

        assertFalse(ReviewTriageActions.deletable(empty), "the one gate refuses an empty thread");
        assertTrue(ReviewTriageActions.deletable(ownComment("c2", true)));
        assertTrue(await(actions.edit(empty.key(), "renamed it", Severity.BLOCKING)).isEmpty(),
                "refused, not an index error from rewriting a missing first message");
        assertEquals(empty, stored(empty.id()), "the store is left untouched");
        assertTrue(await(actions.delete(empty.key())).isEmpty());
        assertEquals(empty, stored(empty.id()));
    }

    @Test
    void editJudgesTheGateOnTheFindingTheStoreHoldsAtTheWrite() {
        ReviewAnnotation draft = ownComment("c1", true);
        store.upsert(draft);
        // The comment is sent to the session after the Edit link was drawn from the draft.
        store.upsert(draft.withStatus(AnnotationStatus.SENT));

        assertTrue(await(actions.edit(draft.key(), "renamed it", Severity.BLOCKING)).isEmpty());
        assertEquals(draft.withStatus(AnnotationStatus.SENT), stored(draft.id()),
                "a sent comment's text is no longer the reviewer's to change");
    }

    @Test
    void editOfAnUnknownKeyChangesNothing() {
        assertTrue(await(actions.edit(new ReviewAnnotation.Key("rs_a", "absent"), "no", Severity.BLOCKING))
                .isEmpty());
    }

    @Test
    void dismissKeepsEveryUnrelatedField() {
        ReviewAnnotation original = finding("f1", Triage.PROPOSED, true);
        store.upsert(original);

        ReviewAnnotation dismissed = await(actions.dismiss(new ReviewAnnotation.Key("rs_a", "f1")))
                .orElseThrow();

        assertEquals(Triage.DISMISSED, dismissed.triage());
        assertEquals(original.postToPr(), dismissed.postToPr());
        assertEquals(original.status(), dismissed.status());
        assertEquals(original.thread(), dismissed.thread());
        assertEquals(original.title(), dismissed.title());
        assertEquals(original.author(), dismissed.author());
        assertEquals(original.startKey(), dismissed.startKey());
        assertEquals(original.endKey(), dismissed.endKey());
        assertEquals(original.severity(), dismissed.severity());
        assertEquals(original.severityOverride(), dismissed.severityOverride());
        assertEquals(original.withheldBy(), dismissed.withheldBy());
        assertEquals(Triage.DISMISSED, stored("f1").triage());
    }

    @Test
    void undoReturnsToProposedAndKeepsEveryUnrelatedField() {
        ReviewAnnotation original = finding("f1", Triage.CONFIRMED, true);
        store.upsert(original);

        ReviewAnnotation undone = await(actions.undo(new ReviewAnnotation.Key("rs_a", "f1")))
                .orElseThrow();

        assertEquals(Triage.PROPOSED, undone.triage());
        // postToPr is a separate decision: undoing the triage does not undo
        // the promotion the confirm made.
        assertTrue(undone.postToPr());
        assertEquals(original.thread(), undone.thread());
        assertEquals(original.status(), undone.status());
        assertEquals(Triage.PROPOSED, stored("f1").triage());
    }

    @Test
    void triageOfAnUnknownKeyChangesNothing() {
        assertTrue(await(actions.confirm(new ReviewAnnotation.Key("rs_a", "gone"))).isEmpty());
        assertTrue(await(actions.dismiss(new ReviewAnnotation.Key("rs_a", "gone"))).isEmpty());
        assertTrue(await(actions.undo(new ReviewAnnotation.Key("rs_a", "gone"))).isEmpty());
        assertTrue(store.forScope("rs_a").isEmpty());
    }

    // --- comments (AC3) ------------------------------------------------------

    @Test
    void commentAppendsAYouMessageStampedByTheInjectedClock() {
        ReviewAnnotation original = finding("f1", Triage.PROPOSED, false);
        store.upsert(original);

        ReviewTriageActions.CommentOutcome outcome =
                await(actions.comment(new ReviewAnnotation.Key("rs_a", "f1"), "Looks wrong here"));

        assertEquals(ReviewTriageActions.CommentOutcome.State.APPENDED, outcome.state());
        ReviewAnnotation updated = outcome.finding();
        assertEquals(original.thread().size() + 1, updated.thread().size());
        ReviewAnnotation.Message reply = updated.thread().get(updated.thread().size() - 1);
        assertEquals(new ReviewAnnotation.Message("You", NOW, "Looks wrong here", Optional.empty()),
                reply);
        assertEquals(reply, stored("f1").thread().get(stored("f1").thread().size() - 1));
    }

    @Test
    void aBlankCommentIsRejectedWithoutAMutation() {
        store.upsert(finding("f1", Triage.PROPOSED, false));
        int workersBefore = executor.threads.size();

        ReviewTriageActions.CommentOutcome outcome =
                await(actions.comment(new ReviewAnnotation.Key("rs_a", "f1"), "   "));

        assertEquals(ReviewTriageActions.CommentOutcome.State.BLANK, outcome.state());
        assertNull(outcome.finding());
        assertEquals(1, stored("f1").thread().size(), "blank input must not append anything");
        assertEquals(workersBefore, executor.threads.size(), "blank rejection needs no worker");
    }

    @Test
    void aCommentOnAnUnknownKeyIsMissing() {
        ReviewTriageActions.CommentOutcome outcome =
                await(actions.comment(new ReviewAnnotation.Key("rs_a", "gone"), "hello"));

        assertEquals(ReviewTriageActions.CommentOutcome.State.MISSING, outcome.state());
        assertNull(outcome.finding());
    }

    // --- persistence (AC2/AC3 through the store) -----------------------------

    @Test
    void triageAndCommentsPersistAfterAFlushAndReload() {
        store.upsert(finding("f1", Triage.PROPOSED, false));
        store.upsert(finding("f2", Triage.PROPOSED, false));
        await(actions.confirm(new ReviewAnnotation.Key("rs_a", "f1")));
        await(actions.comment(new ReviewAnnotation.Key("rs_a", "f1"), "please fix"));
        await(actions.dismiss(new ReviewAnnotation.Key("rs_a", "f2")));
        store.flushPendingSaves();
        store.close();

        AnnotationStore reloaded = new AnnotationStore(temp.resolve("annotations.json"));
        try {
            ReviewAnnotation confirmed = reloaded.byId("rs_a", "f1").orElseThrow();
            assertEquals(Triage.CONFIRMED, confirmed.triage());
            assertTrue(confirmed.postToPr());
            ReviewAnnotation.Message last = confirmed.thread().get(confirmed.thread().size() - 1);
            assertEquals("You", last.author());
            assertEquals(NOW, last.at());
            assertEquals("please fix", last.text());
            assertEquals(Triage.DISMISSED, reloaded.byId("rs_a", "f2").orElseThrow().triage());
        } finally {
            reloaded.close();
        }
    }

    // --- the batched decisions hand-off (AC4) ----------------------------------

    @Test
    void aDeliveredSendCarriesTheWholeDecisionSetInOnePromptAndMarksEveryFindingSent() {
        store.upsert(finding("f1", Triage.CONFIRMED, true));
        store.upsert(finding("f2", Triage.DISMISSED, false));
        store.upsert(finding("f3", Triage.PROPOSED, false)); // not a decision: never sent
        store.upsert(stored("f1").withReply(new ReviewAnnotation.Message("You", NOW, "please fix the leak")));

        ReviewTriageActions.FixOutcome outcome =
                await(actions.sendDecisions(scope(Optional.of(SESSION)), "src/Main.java"));

        assertEquals(ReviewTriageActions.FixOutcome.State.DELIVERED, outcome.state());
        assertEquals(1, submittedPrompts.size(), "one prompt for the whole decision set");
        assertEquals(SESSION, submittedSession.get());
        // The shared builder's decisions prompt: the agreed finding with the
        // reviewer's comment, then the dismissed one as explicit no-action.
        assertEquals("Address these review findings on \"src/Main.java\", "
                        + "then summarize what you changed: "
                        + "[1] src/Main.java n10: Title f1. You said: \"please fix the leak\". "
                        + "Dismissed by the reviewer, no action needed: "
                        + "[1] src/Main.java n10: Title f2.",
                submittedPrompts.get(0));
        // Both decided findings are SENT; the proposed one is untouched.
        assertEquals(AnnotationStatus.SENT, stored("f1").status());
        assertEquals(AnnotationStatus.SENT, stored("f2").status());
        assertEquals(AnnotationStatus.OPEN, stored("f3").status());
        for (ReviewAnnotation sent : outcome.findings()) {
            assertEquals(AnnotationStatus.SENT, sent.status());
        }
    }

    @Test
    void aPullRequestReviewsSendLeavesTheFindingsMeantForThePrUnsent() {
        store.upsert(finding("f1", Triage.CONFIRMED, true));   // Post to PR: the PR lane's
        store.upsert(finding("f2", Triage.CONFIRMED, false));  // Request fix: the session's
        store.upsert(finding("f3", Triage.DISMISSED, true));   // dismissed: no-action, always sent
        ReviewScope pr = new ReviewScope("rs_a", ReviewScope.Kind.WORKTREE, Path.of("/repo"),
                Optional.of(Path.of("/repo/.wt/a")), "base0", "pr-7",
                Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())), Optional.of(SESSION), Optional.empty());

        assertEquals(ReviewTriageActions.FixOutcome.State.DELIVERED,
                await(actions.sendDecisions(pr, "PR #7")).state());

        assertEquals(AnnotationStatus.OPEN, stored("f1").status(), "a PR-bound finding waits for the PR lane");
        assertEquals(AnnotationStatus.SENT, stored("f2").status());
        assertEquals(AnnotationStatus.SENT, stored("f3").status());
        assertFalse(submittedPrompts.get(0).contains("Title f1"), submittedPrompts.get(0));
    }

    @Test
    void aSendWithoutABoundSessionSendsNothingAndMarksNothing() {
        store.upsert(finding("f1", Triage.CONFIRMED, true));

        ReviewTriageActions.FixOutcome outcome =
                await(actions.sendDecisions(scope(Optional.empty()), "src/Main.java"));

        assertEquals(ReviewTriageActions.FixOutcome.State.NO_SESSION, outcome.state());
        assertTrue(outcome.findings().isEmpty());
        assertTrue(submittedPrompts.isEmpty(), "no session means no submission attempt");
        assertEquals(AnnotationStatus.OPEN, stored("f1").status());
    }

    @Test
    void anEmptyBatchIsRefusedBeforeAPromptIsBuilt() {
        store.upsert(finding("f1", Triage.PROPOSED, false)); // no decision yet

        ReviewTriageActions.FixOutcome outcome =
                await(actions.sendDecisions(scope(Optional.of(SESSION)), "src/Main.java"));

        assertEquals(ReviewTriageActions.FixOutcome.State.EMPTY, outcome.state());
        assertTrue(submittedPrompts.isEmpty());
    }

    @Test
    void anAlreadySentFindingIsNeverSentTwice() {
        store.upsert(finding("f1", Triage.CONFIRMED, true));
        await(actions.sendDecisions(scope(Optional.of(SESSION)), "src/Main.java"));
        submittedPrompts.clear();

        ReviewTriageActions.FixOutcome outcome =
                await(actions.sendDecisions(scope(Optional.of(SESSION)), "src/Main.java"));

        assertEquals(ReviewTriageActions.FixOutcome.State.EMPTY, outcome.state());
        assertTrue(submittedPrompts.isEmpty(), "SENT findings are outside every later batch");
    }

    @Test
    void aRefusedSendMarksNothing() {
        store.upsert(finding("f1", Triage.CONFIRMED, true));
        submitAnswer.set(PromptOutcome.REFUSED);

        ReviewTriageActions.FixOutcome outcome =
                await(actions.sendDecisions(scope(Optional.of(SESSION)), "src/Main.java"));

        assertEquals(ReviewTriageActions.FixOutcome.State.REFUSED, outcome.state());
        assertTrue(outcome.findings().isEmpty());
        assertEquals(AnnotationStatus.OPEN, stored("f1").status());
    }

    @Test
    void aFailedSendMarksNothing() {
        store.upsert(finding("f1", Triage.CONFIRMED, true));
        submitAnswer.set(PromptOutcome.FAILED);

        ReviewTriageActions.FixOutcome outcome =
                await(actions.sendDecisions(scope(Optional.of(SESSION)), "src/Main.java"));

        assertEquals(ReviewTriageActions.FixOutcome.State.FAILED, outcome.state());
        assertTrue(outcome.findings().isEmpty());
        assertEquals(AnnotationStatus.OPEN, stored("f1").status());
    }

    @Test
    void aResolvedFindingIsOutsideEveryBatch() {
        ReviewAnnotation resolved = new ReviewAnnotation(
                "rs_a", "f1", "src/Main.java", "n10", "n12",
                Severity.QUESTION, Confidence.HIGH, Optional.of("Title f1"), "Claude", AT,
                List.of(), Optional.empty(), Optional.empty(), List.of(),
                List.of(new ReviewAnnotation.Message("Claude", AT, "body of f1")),
                Optional.empty(), AnnotationStatus.RESOLVED, Optional.empty(), true,
                Triage.CONFIRMED, Optional.empty());
        store.upsert(resolved);

        ReviewTriageActions.FixOutcome outcome =
                await(actions.sendDecisions(scope(Optional.of(SESSION)), "src/Main.java"));

        assertEquals(ReviewTriageActions.FixOutcome.State.EMPTY, outcome.state());
        assertTrue(submittedPrompts.isEmpty());
    }

    // --- typed-outcome invariants (direct construction) ----------------------

    @Test
    void aCommentOutcomeRejectsANullState() {
        assertThrows(NullPointerException.class,
                () -> new ReviewTriageActions.CommentOutcome(null, null));
        assertThrows(NullPointerException.class,
                () -> new ReviewTriageActions.CommentOutcome(null, finding("f1", Triage.PROPOSED, false)));
    }

    @Test
    void aCommentOutcomeCarriesAFindingExactlyOnAppended() {
        ReviewAnnotation annotation = finding("f1", Triage.PROPOSED, false);
        assertThrows(IllegalArgumentException.class,
                () -> new ReviewTriageActions.CommentOutcome(
                        ReviewTriageActions.CommentOutcome.State.APPENDED, null),
                "APPENDED must carry the updated finding");
        assertThrows(IllegalArgumentException.class,
                () -> new ReviewTriageActions.CommentOutcome(
                        ReviewTriageActions.CommentOutcome.State.BLANK, annotation),
                "BLANK carried nothing, so its finding must be null");
        assertThrows(IllegalArgumentException.class,
                () -> new ReviewTriageActions.CommentOutcome(
                        ReviewTriageActions.CommentOutcome.State.MISSING, annotation),
                "MISSING carried nothing, so its finding must be null");
        assertEquals(annotation,
                new ReviewTriageActions.CommentOutcome(
                        ReviewTriageActions.CommentOutcome.State.APPENDED, annotation).finding());
        assertNull(new ReviewTriageActions.CommentOutcome(
                ReviewTriageActions.CommentOutcome.State.BLANK, null).finding());
    }

    @Test
    void aFixOutcomeRejectsANullStateAndANullList() {
        assertThrows(NullPointerException.class,
                () -> new ReviewTriageActions.FixOutcome(
                        null, List.of(finding("f1", Triage.CONFIRMED, true))));
        assertThrows(NullPointerException.class,
                () -> new ReviewTriageActions.FixOutcome(
                        ReviewTriageActions.FixOutcome.State.DELIVERED, null));
    }

    @Test
    void aFixOutcomeForbidsFindingsOutsideDeliveredAndAllowsAnEmptyDelivered() {
        // DELIVERED can legitimately be empty: every handed-off finding can
        // disappear from the store before its SENT mutation lands.
        ReviewTriageActions.FixOutcome emptyDelivered = new ReviewTriageActions.FixOutcome(
                ReviewTriageActions.FixOutcome.State.DELIVERED, List.of());
        assertEquals(ReviewTriageActions.FixOutcome.State.DELIVERED, emptyDelivered.state());
        assertTrue(emptyDelivered.findings().isEmpty());
        for (ReviewTriageActions.FixOutcome.State state : ReviewTriageActions.FixOutcome.State.values()) {
            if (state == ReviewTriageActions.FixOutcome.State.DELIVERED) {
                continue;
            }
            assertThrows(IllegalArgumentException.class,
                    () -> new ReviewTriageActions.FixOutcome(state,
                            List.of(finding("f1", Triage.CONFIRMED, true))),
                    "only DELIVERED carries findings, not " + state);
        }
    }

    @Test
    void aFixOutcomeDefensivelyCopiesTheHandedList() {
        ReviewAnnotation annotation = finding("f1", Triage.CONFIRMED, true);
        List<ReviewAnnotation> handed = new ArrayList<>();
        handed.add(annotation);

        ReviewTriageActions.FixOutcome outcome = new ReviewTriageActions.FixOutcome(
                ReviewTriageActions.FixOutcome.State.DELIVERED, handed);
        handed.clear();

        assertEquals(List.of(annotation), outcome.findings(),
                "mutating the caller's list must not leak into the outcome");
        assertThrows(UnsupportedOperationException.class,
                () -> outcome.findings().add(annotation),
                "the outcome's list is unmodifiable");
    }

    // --- threading and failures (AC8, never-pretend) --------------------------

    @Test
    void everyStoreMutationRunsOnTheInjectedExecutorNotTheCallerThread() {
        store.upsert(finding("f1", Triage.PROPOSED, false));
        List<Thread> mutationThreads = new CopyOnWriteArrayList<>();
        store.addChangeListener(key -> mutationThreads.add(Thread.currentThread()));

        await(actions.confirm(new ReviewAnnotation.Key("rs_a", "f1")));
        await(actions.comment(new ReviewAnnotation.Key("rs_a", "f1"), "note"));
        await(actions.sendDecisions(scope(Optional.of(SESSION)), "src/Main.java"));

        assertFalse(executor.threads.isEmpty(), "the work must have gone through the executor");
        for (Thread thread : executor.threads) {
            assertEquals("triage-test-worker", thread.getName());
        }
        assertFalse(mutationThreads.isEmpty(), "mutations happened");
        for (Thread thread : mutationThreads) {
            assertEquals("triage-test-worker", thread.getName(),
                    "store mutations must run on the injected executor");
        }
        assertEquals(executor.threads.size(), mutationThreads.size(),
                "every executor command here was one store mutation");
    }

    @Test
    void aThrowingSubmitterFailsTheFutureAndMarksNothing() {
        store.upsert(finding("f1", Triage.CONFIRMED, true));
        ReviewTriageActions broken = new ReviewTriageActions(store, executor,
                (session, prompt) -> {
                    throw new IllegalStateException("registry is gone");
                },
                Clock.fixed(NOW, ZoneOffset.UTC));

        CompletableFuture<ReviewTriageActions.FixOutcome> future =
                broken.sendDecisions(scope(Optional.of(SESSION)), "src/Main.java");
        ExecutionException failure =
                assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof IllegalStateException);
        assertEquals(AnnotationStatus.OPEN, stored("f1").status(), "a failure must mark nothing");
    }

    @Test
    void aDisposedStoreRefusesLoudlyInsteadOfPretendingSuccess() {
        store.upsert(finding("f1", Triage.PROPOSED, false));
        store.close();

        CompletableFuture<Optional<ReviewAnnotation>> future =
                actions.confirm(new ReviewAnnotation.Key("rs_a", "f1"));
        ExecutionException failure =
                assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof RejectedExecutionException,
                "a closed store's save executor must refuse, not report success");
    }

    // --- request fix and challenge (W2) ------------------------------------------

    @Test
    void requestFixConfirmsForTheSessionLaneWhateverPostToPrWas() {
        store.upsert(finding("f1", Triage.PROPOSED, true));

        ReviewAnnotation fixed = await(actions.requestFix(new ReviewAnnotation.Key("rs_a", "f1"))).orElseThrow();

        assertEquals(Triage.CONFIRMED, fixed.triage());
        assertFalse(fixed.postToPr(), "a fix request goes to the session, never to the pull request");
        assertEquals(fixed, stored("f1"));
    }

    @Test
    void routeMovesAnAlreadyConfirmedFindingBetweenThePrAndTheSessionLane() {
        // A reviewer's comment in a pull request review: born confirmed, meant for the PR.
        store.upsert(finding("f1", Triage.CONFIRMED, true));
        ReviewAnnotation.Key key = new ReviewAnnotation.Key("rs_a", "f1");

        ReviewAnnotation toSession = await(actions.route(key, false)).orElseThrow();
        assertEquals(Triage.CONFIRMED, toSession.triage());
        assertFalse(toSession.postToPr(), "moved to the session lane");
        assertTrue(ReviewTriageActions.forSession(toSession, true));
        assertEquals(toSession, stored("f1"));

        ReviewAnnotation toPr = await(actions.route(key, true)).orElseThrow();
        assertTrue(toPr.postToPr(), "and back: confirm alone would not move an already-confirmed finding");
        assertFalse(ReviewTriageActions.forSession(toPr, true));
        assertEquals(toPr, stored("f1"));
    }

    @Test
    void routeMovesOnlyAFindingThatIsStillAnOutboxItem() {
        // Each changed since its Outbox row was drawn: already sent to the agent, undone, dismissed.
        ReviewAnnotation sent = finding("f1", Triage.CONFIRMED, false).withStatus(AnnotationStatus.SENT);
        ReviewAnnotation undone = finding("f2", Triage.PROPOSED, false);
        ReviewAnnotation dismissed = finding("f3", Triage.DISMISSED, false);
        store.upsert(sent);
        store.upsert(undone);
        store.upsert(dismissed);

        await(actions.route(new ReviewAnnotation.Key("rs_a", "f1"), true));
        await(actions.route(new ReviewAnnotation.Key("rs_a", "f2"), true));
        await(actions.route(new ReviewAnnotation.Key("rs_a", "f3"), true));

        assertFalse(stored("f1").postToPr(), "a finding the agent was sent is never also posted");
        assertEquals(Triage.PROPOSED, stored("f2").triage(), "an undo is not re-confirmed");
        assertFalse(stored("f2").postToPr());
        assertEquals(Triage.DISMISSED, stored("f3").triage());
        assertFalse(stored("f3").postToPr());
    }

    @Test
    void routeOfAGoneFindingIsEmpty() {
        assertTrue(await(actions.route(new ReviewAnnotation.Key("rs_a", "nope"), false)).isEmpty());
    }

    @Test
    void aChallengeAppendsTheMessageThenAsksTheSessionToAnswerIt() {
        store.upsert(finding("f1", Triage.PROPOSED, false));

        ReviewTriageActions.ChallengeOutcome outcome = await(actions.challenge(
                new ReviewAnnotation.Key("rs_a", "f1"), "Is this really a leak?", scope(Optional.of(SESSION))));

        assertEquals(ReviewTriageActions.ChallengeOutcome.State.DELIVERED, outcome.state());
        ReviewAnnotation.Message last = stored("f1").thread().get(stored("f1").thread().size() - 1);
        assertEquals("You", last.author());
        assertEquals("Is this really a leak?", last.text());
        assertEquals(SESSION, submittedSession.get());
        assertEquals(List.of(ReviewInstructions.forFindingQuestion("rs_a", "f1")), submittedPrompts);
    }

    @Test
    void aChallengeThatCannotBeDeliveredKeepsTheMessageAndSaysSo() {
        store.upsert(finding("f1", Triage.PROPOSED, false));
        submitAnswer.set(PromptOutcome.REFUSED);

        ReviewTriageActions.ChallengeOutcome outcome = await(actions.challenge(
                new ReviewAnnotation.Key("rs_a", "f1"), "Why?", scope(Optional.of(SESSION))));

        assertEquals(ReviewTriageActions.ChallengeOutcome.State.REFUSED, outcome.state());
        assertEquals(2, stored("f1").thread().size(), "the reviewer's message stays in the thread");
    }

    @Test
    void aBlankOrUnboundChallengeWritesNothing() {
        store.upsert(finding("f1", Triage.PROPOSED, false));
        ReviewAnnotation.Key key = new ReviewAnnotation.Key("rs_a", "f1");

        assertEquals(ReviewTriageActions.ChallengeOutcome.State.BLANK,
                await(actions.challenge(key, "  ", scope(Optional.of(SESSION)))).state());
        assertEquals(ReviewTriageActions.ChallengeOutcome.State.NO_SESSION,
                await(actions.challenge(key, "Why?", scope(Optional.empty()))).state());
        assertEquals(1, stored("f1").thread().size());
        assertTrue(submittedPrompts.isEmpty());
    }

    @Test
    void aChallengeOfAGoneFindingIsMissingAndSendsNothing() {
        assertEquals(ReviewTriageActions.ChallengeOutcome.State.MISSING, await(actions.challenge(
                new ReviewAnnotation.Key("rs_a", "gone"), "Why?", scope(Optional.of(SESSION)))).state());
        assertTrue(submittedPrompts.isEmpty());
    }
}
