package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitState;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PullRequestTarget;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionWorkspace;
import app.drydock.git.GhCliService.BranchPullRequest;
import app.drydock.git.GhCliService.PrInfo.PrLifecycle;
import app.drydock.intellij.tasks.TaskNode.TaskRow;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BabysitActions}' pure and memory-only parts: a failed start's text,
 * the stale-badge and stale-assignment gates, the assigned start's refusal
 * and busy claim, and what a Stop names.
 */
class BabysitActionsTest {

    private static BranchPullRequest pr(int number, PrLifecycle state, String head) {
        return new BranchPullRequest(number, state, false, head, "title", Optional.empty(), false, Set.of());
    }

    @Test
    void aFailedStartSaysWhatWentWrongThroughTheFutureWrappers() {
        assertEquals("Could not start a babysitter for PR #12: Drydock did not answer in time.",
                BabysitActions.startFailure(12, new TimeoutException()));
        String wrapped = BabysitActions.startFailure(12, new ExecutionException(
                new CompletionException(new IllegalStateException("git worktree add failed"))));
        assertTrue(wrapped.startsWith("Could not start a babysitter for PR #12: "), wrapped);
        assertTrue(wrapped.contains("git worktree add failed"), wrapped);
    }

    @Test
    void theStopQuestionNamesThePrAndWhatStays() {
        BabysitPairing pairing = new BabysitPairing(ManagedSessionId.newId(), ManagedSessionId.newId(),
                RepositoryId.newId(), 12, BabysitState.WATCHING);
        assertEquals("Stop babysitting PR #12? The babysitter's agent is stopped and nothing watches the pull"
                + " request any more. Its session stays until you remove it with Done.",
                BabysitActions.stopQuestion(pairing));
    }

    @Test
    void aStartGoesOnOnlyWhenTheLiveJoinStillResolvesTheClickedOpenPr() {
        BranchPullRequest clicked = pr(12, PrLifecycle.OPEN, "feat/x");

        assertEquals(Optional.empty(), BabysitActions.staleStartReason(clicked,
                Optional.of(pr(12, PrLifecycle.OPEN, "feat/x"))));
        assertTrue(BabysitActions.staleStartReason(clicked, Optional.empty()).orElseThrow().contains("#12"));
        assertTrue(BabysitActions.staleStartReason(clicked, Optional.of(pr(13, PrLifecycle.OPEN, "feat/x")))
                .orElseThrow().contains("PR #13, not #12"));
        assertTrue(BabysitActions.staleStartReason(clicked, Optional.of(pr(12, PrLifecycle.MERGED, "feat/x")))
                .orElseThrow().contains("merged"));
        assertTrue(BabysitActions.staleStartReason(clicked, Optional.of(pr(12, PrLifecycle.OPEN, "feat/y")))
                .orElseThrow().contains("head branch changed"));
    }

    @Test
    void aStopNamesTheEngagementActiveNowNotTheBadgesStoppedOne() {
        ManagedSessionId watched = ManagedSessionId.newId();
        RepositoryId repository = RepositoryId.newId();
        BabysitPairing old = new BabysitPairing(ManagedSessionId.newId(), watched, repository, 12,
                BabysitState.STOPPED);
        BabysitPairing replacement = new BabysitPairing(ManagedSessionId.newId(), watched, repository, 13,
                BabysitState.WATCHING);
        ApplicationState state = ApplicationState.empty().withPairings(List.of(old, replacement));

        assertEquals(Optional.of(replacement), BabysitActions.currentEngagement(state, watched));
        assertEquals(Optional.of(replacement),
                BabysitActions.currentEngagement(state, replacement.babysitterId()));
        assertEquals(Optional.empty(), BabysitActions.currentEngagement(state, old.babysitterId()));
    }

    private static final PullRequestTarget TARGET = PullRequestTarget.fromUrl("https://github.com/o/r/pull/9");

    private static BranchPullRequest pr(int number, PrLifecycle state, String head, String url) {
        return new BranchPullRequest(number, state, false, head, "title", Optional.of(url), false, Set.of());
    }

    @Test
    void aTargetedSessionOffersOnlyTheAssignedStartWhateverItsBadgeShows() {
        TaskRow assigned = row(TARGET);
        assertEquals(Optional.of(TARGET), BabysitActions.assignedTarget(assigned));
        assertTrue(BabysitActions.offersAssignedStart(assigned));
        assertFalse(BabysitActions.offersStart(assigned));
        assertEquals("Babysit Assigned PR #9", BabysitActions.assignedStartText(assigned));

        // A targeted row's badge is the target's own PR: still the assigned
        // start alone, never a branch start the live join cannot confirm.
        TaskRow badged = withBranchPr(assigned, 9, PrLifecycle.OPEN, "feature/x");
        assertEquals(Optional.of(TARGET), BabysitActions.assignedTarget(badged));
        assertFalse(BabysitActions.offersStart(badged));
        TaskRow otherNumber = withBranchPr(assigned, 12, PrLifecycle.OPEN, "feature/x");
        assertEquals(Optional.of(TARGET), BabysitActions.assignedTarget(otherNumber));
        assertFalse(BabysitActions.offersStart(otherNumber));

        // No target: the branch start, and no assigned one.
        TaskRow untargeted = withBranchPr(row(null), 12, PrLifecycle.OPEN, "feature/x");
        assertFalse(BabysitActions.offersAssignedStart(untargeted));
        assertTrue(BabysitActions.offersStart(untargeted));
    }

    @Test
    void anAssignedStartNeedsTheTargetItselfOpenOnAPlainHead() {
        assertTrue(BabysitActions.assignedStartRefusal(TARGET, Optional.empty()).orElseThrow()
                .contains("could not be read"));
        assertTrue(BabysitActions.assignedStartRefusal(TARGET,
                Optional.of(pr(9, PrLifecycle.MERGED, "feature/x", TARGET.url()))).orElseThrow().contains("merged"));
        assertTrue(BabysitActions.assignedStartRefusal(TARGET,
                Optional.of(pr(9, PrLifecycle.OPEN, "-x", TARGET.url()))).orElseThrow().contains("refspec"));
        String elsewhere = BabysitActions.assignedStartRefusal(TARGET,
                Optional.of(pr(9, PrLifecycle.OPEN, "feature/x", "https://github.com/other/r/pull/9"))).orElseThrow();
        assertTrue(elsewhere.startsWith("Could not start a babysitter for PR #9: it belongs to another repository"),
                elsewhere);
        assertEquals(Optional.empty(), BabysitActions.assignedStartRefusal(TARGET,
                        Optional.of(pr(9, PrLifecycle.OPEN, "feature/y", TARGET.url()))),
                "the PR is the identity: a changed head branch is simply what the babysitter starts on");
    }

    @Test
    void anAssignedStartGoesOnOnlyWhileTheLiveSessionStillNamesTheClickedTarget() {
        ManagedAgentSession clicked = row(TARGET).session();
        assertEquals(Optional.empty(), BabysitActions.staleAssignmentReason(TARGET, Optional.of(clicked)));
        assertTrue(BabysitActions.staleAssignmentReason(TARGET, Optional.empty()).orElseThrow()
                .contains("no longer exists"));
        assertTrue(BabysitActions.staleAssignmentReason(TARGET,
                Optional.of(clicked.toBuilder().targetPullRequest(Optional.empty()).build())).orElseThrow()
                .contains("no longer assigned"));
        PullRequestTarget reassigned = PullRequestTarget.fromUrl("https://github.com/o/r/pull/10");
        assertTrue(BabysitActions.staleAssignmentReason(TARGET,
                Optional.of(clicked.toBuilder().targetPullRequest(Optional.of(reassigned)).build())).orElseThrow()
                .contains("now assigned https://github.com/o/r/pull/10, not https://github.com/o/r/pull/9"));
        PullRequestTarget sameNumberElsewhere = PullRequestTarget.fromUrl("https://github.com/other/r/pull/9");
        assertTrue(BabysitActions.staleAssignmentReason(TARGET,
                Optional.of(clicked.toBuilder().targetPullRequest(Optional.of(sameNumberElsewhere)).build()))
                .isPresent(), "the same number in another repository is another PR");
    }

    @Test
    void anAssignedStartClaimsTheSessionOnceUntilReleased() {
        TaskRow assigned = row(TARGET);
        ManagedSessionId id = assigned.session().id();
        try {
            assertEquals(Optional.of(TARGET), BabysitActions.claimAssignedStart(assigned));
            assertFalse(BabysitActions.available(id));
            assertEquals(Optional.empty(), BabysitActions.claimAssignedStart(assigned),
                    "a second click while the first start is in flight launches nothing");
            BabysitActions.release(id);
            assertTrue(BabysitActions.available(id));
            assertEquals(Optional.of(TARGET), BabysitActions.claimAssignedStart(assigned));
        } finally {
            BabysitActions.release(id);
        }
        assertEquals(Optional.empty(), BabysitActions.claimAssignedStart(row(null)), "no target, no claim");
        assertTrue(BabysitActions.available(id));
    }

    private static TaskRow row(PullRequestTarget target) {
        ManagedAgentSession session = new ManagedAgentSession.Builder(
                ManagedSessionId.newId(), RepositoryId.newId(), "Fix allocation profile",
                AgentBinding.unlaunched(AgentKind.CLAUDE, SessionMode.WRITES),
                SessionWorkspace.inRepository(Path.of("/work/profiling-backend-fix").toAbsolutePath()), Instant.now())
                .build();
        if (target != null) {
            session = session.toBuilder().targetPullRequest(Optional.of(target)).build();
        }
        return new TaskRow(session, Optional.empty(), false, Optional.of("feature/x"),
                new TaskPlacement.Idle(true), false, false, false);
    }

    private static TaskRow withBranchPr(TaskRow row, int number, PrLifecycle state, String head) {
        return new TaskRow(row.session(), row.activity(), row.running(), row.branch(), row.placement(),
                row.readOnly(), row.folderMissing(), row.resumable(), Optional.of(pr(number, state, head)));
    }
}
