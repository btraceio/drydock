package app.drydock.review;

import app.drydock.domain.ManagedSessionId;
import app.drydock.git.ReviewBase;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Minting identity, addressability and revocation (Review MCP schema §0).
 * The idempotence tests are the load-bearing ones: scopes are re-derived on
 * every worktree/repository change, and a fresh handle per pass would orphan
 * every finding, thread, draft and verdict keyed by {@code (scopeId, …)}.
 */
class ReviewScopeRegistryTest {

    private final ReviewScopeRegistry registry = new ReviewScopeRegistry();
    private final ManagedSessionId owner = ManagedSessionId.newId();
    private final ManagedSessionId stranger = ManagedSessionId.newId();

    private static ReviewScope worktreeSpec(String head, Optional<ManagedSessionId> session) {
        return ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE, Path.of("/repo"),
                Optional.of(Path.of("/wt/" + head)), "master", head, Optional.empty(), session);
    }

    @Test
    void mintingAssignsAnOpaqueIdInTheDocumentedShape() {
        ReviewScope scope = registry.mint(worktreeSpec("feat/a", Optional.empty()));

        assertTrue(scope.id().startsWith("rs_"), scope.id());
        assertEquals(21, scope.id().length(), scope.id());
        assertEquals(Optional.of(scope), registry.byId(scope.id()));
    }

    @Test
    void mintingTheSameIdentityTwiceReusesTheHandle() {
        ReviewScope first = registry.mint(worktreeSpec("feat/a", Optional.empty()));
        ReviewScope again = registry.mint(worktreeSpec("feat/a", Optional.empty()));

        assertEquals(first.id(), again.id());
        assertEquals(1, registry.scopes().size());
    }

    /**
     * The regression test for a silent data-loss bug: base and head used to
     * be part of scope identity, so anything that moved them -- checking out
     * a pull request, or a plain `git switch` in the main checkout --
     * re-derived every worktree's handle. Findings and verdicts are keyed by
     * (scopeId, …), so they vanished from the UI while sitting untouched in
     * the store under the old handle, with nothing on screen to say so.
     */
    @Test
    void aScopeKeepsItsHandleWhenTheBaseBranchMoves() {
        ReviewScope before = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE,
                Path.of("/repo"), Optional.of(Path.of("/wt/feat")), "master", "feat",
                Optional.empty(), Optional.empty()));

        ReviewScope after = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE,
                Path.of("/repo"), Optional.of(Path.of("/wt/feat")), "pr-412", "feat",
                Optional.empty(), Optional.empty()));

        assertEquals(before.id(), after.id(),
                "a moved base must not orphan the worktree's findings");
        assertEquals("pr-412", registry.byId(after.id()).orElseThrow().base(),
                "the new base is still stored; only the identity ignores it");
    }

    /** A commit inside the worktree moves its head; that is not a different review. */
    @Test
    void aScopeKeepsItsHandleWhenTheHeadMoves() {
        ReviewScope before = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE,
                Path.of("/repo"), Optional.of(Path.of("/wt/feat")), "master", "feat",
                Optional.empty(), Optional.empty()));

        ReviewScope after = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE,
                Path.of("/repo"), Optional.of(Path.of("/wt/feat")), "master", "feat/renamed",
                Optional.empty(), Optional.empty()));

        assertEquals(before.id(), after.id());
    }

    /** Two worktrees are two reviews, however alike their branches look. */
    @Test
    void differentWorktreesStillGetDifferentHandles() {
        ReviewScope a = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE,
                Path.of("/repo"), Optional.of(Path.of("/wt/a")), "master", "same",
                Optional.empty(), Optional.empty()));
        ReviewScope b = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE,
                Path.of("/repo"), Optional.of(Path.of("/wt/b")), "master", "same",
                Optional.empty(), Optional.empty()));

        assertNotEquals(a.id(), b.id());
    }

    /** Two pull requests are two reviews even before either is checked out. */
    @Test
    void differentPullRequestsGetDifferentHandles() {
        ReviewScope a = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.PR,
                Path.of("/repo"), Optional.empty(), "main", "feat",
                Optional.of(new ReviewScope.PullRequestRef(412, Optional.empty())), Optional.empty()));
        ReviewScope b = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.PR,
                Path.of("/repo"), Optional.empty(), "main", "feat",
                Optional.of(new ReviewScope.PullRequestRef(418, Optional.empty())), Optional.empty()));

        assertNotEquals(a.id(), b.id());
    }

    @Test
    void urlReviewsSeparateSameNumberAcrossRepositoriesAndKeepTheirHandlesAcrossCommitChanges() {
        ReviewScope first = pinnedScope("Owner/Repo", "a".repeat(40));
        ReviewScope updated = pinnedScope("owner/repo", "b".repeat(40));
        ReviewScope other = pinnedScope("another/repo", "b".repeat(40));
        ReviewScope legacy = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE, first.repoRoot(),
                first.worktree(), first.base(), first.head(), first.pr(), first.sessionId()));

        assertEquals(first.id(), updated.id());
        assertEquals(updated.base(), registry.byId(first.id()).orElseThrow().base());
        assertNotEquals(first.id(), other.id());
        assertNotEquals(first.id(), legacy.id());
    }

    @Test
    void aPinnedBaseCannotBeBuiltWithoutThePullRequestsUrl() {
        Optional<ReviewBase.Origin> pinned = Optional.of(ReviewBase.Origin.PULL_REQUEST_PINNED);
        for (Optional<ReviewScope.PullRequestRef> pr : List.of(Optional.<ReviewScope.PullRequestRef>empty(),
                Optional.of(new ReviewScope.PullRequestRef(17, Optional.empty())),
                Optional.of(new ReviewScope.PullRequestRef(17, Optional.of("https://github.com/owner/repo/pull/18"))))) {
            assertThrows(IllegalArgumentException.class, () -> ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE,
                    Path.of("/repo"), Optional.of(Path.of("/wt/pr-17")), "a".repeat(40), "pr-17", pr,
                    Optional.of(owner), pinned), pr::toString);
        }
        // Without the pin, a PR ref with no URL is an ordinary scope with no explicit target.
        ReviewScope unpinned = ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE, Path.of("/repo"),
                Optional.of(Path.of("/wt/pr-17")), "main", "pr-17",
                Optional.of(new ReviewScope.PullRequestRef(17, Optional.empty())), Optional.of(owner));
        assertEquals(Optional.empty(), unpinned.explicitPullRequest());
    }

    private ReviewScope pinnedScope(String repository, String base) {
        return registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE, Path.of("/repo"),
                Optional.of(Path.of("/wt/pr-17")), base, "pr-17",
                Optional.of(new ReviewScope.PullRequestRef(17, Optional.of("https://github.com/" + repository + "/pull/17"))),
                Optional.of(owner), Optional.of(ReviewBase.Origin.PULL_REQUEST_PINNED)));
    }

    @Test
    void differentIdentitiesGetDifferentHandles() {
        ReviewScope a = registry.mint(worktreeSpec("feat/a", Optional.empty()));
        ReviewScope b = registry.mint(worktreeSpec("feat/b", Optional.empty()));

        assertNotEquals(a.id(), b.id());
        assertEquals(2, registry.scopes().size());
    }

    @Test
    void remintingUpdatesTheStoredValueButKeepsTheId() {
        ReviewScope sessionless = registry.mint(worktreeSpec("feat/a", Optional.empty()));
        ManagedSessionId session = ManagedSessionId.newId();

        ReviewScope bound = registry.mint(worktreeSpec("feat/a", Optional.of(session)));

        assertEquals(sessionless.id(), bound.id());
        assertEquals(Optional.of(session), registry.byId(bound.id()).orElseThrow().sessionId());
    }

    @Test
    void aSessionCannotAddressAnotherSessionsScope() {
        // Review is hosted by the session that owns the checkout, so a handle
        // to someone else's checkout is no longer something an agent can hold.
        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, Path.of("/repo"), Optional.of(Path.of("/wt")),
                "main", "feature/x", Optional.empty(), Optional.of(owner)));

        assertFalse(registry.isAddressableBy(scope.id(), stranger));
    }

    @Test
    void aSessionCanAddressItsOwnScope() {
        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, Path.of("/repo"), Optional.of(Path.of("/wt")),
                "main", "feature/x", Optional.empty(), Optional.of(owner)));

        assertTrue(registry.isAddressableBy(scope.id(), owner));
    }

    @Test
    void revokingDropsTheHandleAndWithItEveryWayToAddressIt() {
        ReviewScope scope = registry.mint(worktreeSpec("feat/a", Optional.of(owner)));

        registry.revoke(scope.id());

        assertEquals(Optional.empty(), registry.byId(scope.id()));
        assertFalse(registry.isAddressableBy(scope.id(), owner));
        assertTrue(registry.scopes().isEmpty());
    }

    @Test
    void anItemThatComesBackAfterRevocationKeepsItsStableHandle() {
        ReviewScope first = registry.mint(worktreeSpec("feat/a", Optional.empty()));
        registry.revoke(first.id());

        ReviewScope second = registry.mint(worktreeSpec("feat/a", Optional.empty()));

        assertEquals(first.id(), second.id());
    }

    @Test
    void registriesWithTheSamePersistedSecretMintTheSameHandle() {
        byte[] secret = new byte[32];
        ReviewScopeRegistry beforeRestart = new ReviewScopeRegistry(secret);
        ReviewScopeRegistry afterRestart = new ReviewScopeRegistry(secret);

        assertEquals(beforeRestart.mint(worktreeSpec("feat/a", Optional.empty())).id(),
                afterRestart.mint(worktreeSpec("feat/a", Optional.empty())).id());
    }

    @Test
    void listenersSeeMintUpdateAndRevoke() {
        List<String> seen = new ArrayList<>();
        Runnable unsubscribe = registry.addChangeListener(seen::add);

        ReviewScope scope = registry.mint(worktreeSpec("feat/a", Optional.empty()));
        registry.mint(worktreeSpec("feat/a", Optional.of(owner)));
        registry.revoke(scope.id());
        unsubscribe.run();
        registry.mint(worktreeSpec("feat/b", Optional.empty()));

        assertEquals(List.of(scope.id(), scope.id(), scope.id()), seen);
    }

    @Test
    void remintingAnUnchangedScopeDoesNotNotify() {
        List<String> seen = new ArrayList<>();
        registry.addChangeListener(seen::add);

        ReviewScope scope = registry.mint(worktreeSpec("feat/a", Optional.empty()));
        registry.mint(worktreeSpec("feat/a", Optional.empty()));

        assertEquals(List.of(scope.id()), seen);
    }

    @Test
    void rebindMovesAScopeToTheSuccessorSession() {
        ReviewScope scope = registry.mint(worktreeSpec("feat/a", Optional.of(owner)));
        ManagedSessionId successor = ManagedSessionId.newId();

        registry.rebind(owner, successor);

        assertTrue(registry.isAddressableBy(scope.id(), successor));
        assertFalse(registry.isAddressableBy(scope.id(), owner));
    }

    @Test
    void rebindKeepsTheScopeIdSoFindingsAreNotOrphaned() {
        // Findings are keyed by (scopeId, ...). A new id would hide every one
        // of them while leaving it sitting in the store under the old handle.
        ReviewScope scope = registry.mint(worktreeSpec("feat/a", Optional.of(owner)));

        registry.rebind(owner, ManagedSessionId.newId());

        assertEquals(Optional.of(scope.id()), registry.byId(scope.id()).map(ReviewScope::id));
        assertEquals(1, registry.scopes().size());
    }

    @Test
    void rebindLeavesScopesBoundToOtherSessionsAlone() {
        ReviewScope other = registry.mint(worktreeSpec("feat/b", Optional.of(stranger)));

        registry.rebind(owner, ManagedSessionId.newId());

        assertTrue(registry.isAddressableBy(other.id(), stranger));
    }

    @Test
    void rebindNotifiesListenersSoTheBoardRedraws() {
        ReviewScope scope = registry.mint(worktreeSpec("feat/a", Optional.of(owner)));
        List<String> changed = new ArrayList<>();
        registry.addChangeListener(changed::add);

        registry.rebind(owner, ManagedSessionId.newId());

        assertEquals(List.of(scope.id()), changed);
    }

    @Test
    void rebindIgnoresNullsRatherThanThrowingIntoAHandoff() {
        registry.rebind(null, ManagedSessionId.newId());
        registry.rebind(owner, null);
    }

    @Test
    void retargetBaseChangesOnlyTheBaseOfTheLiveEntry() {
        ReviewScope snapshot = registry.mint(worktreeSpec("feat/a", Optional.of(owner)));
        ManagedSessionId successor = ManagedSessionId.newId();
        registry.rebind(owner, successor); // lands after the snapshot was taken
        List<String> changed = new ArrayList<>();
        registry.addChangeListener(changed::add);

        ReviewScope updated = registry.retargetBase(snapshot.id(), "origin/develop",
                Optional.of(ReviewBase.Origin.FORKED_FROM)).orElseThrow();

        assertEquals(snapshot.id(), updated.id());
        assertEquals("origin/develop", updated.base());
        assertEquals(Optional.of(ReviewBase.Origin.FORKED_FROM), updated.baseOrigin());
        assertEquals(Optional.of(successor), updated.sessionId(), "the rebind is not undone");
        assertEquals(updated, registry.byId(snapshot.id()).orElseThrow());
        assertEquals(List.of(snapshot.id()), changed);
    }

    @Test
    void retargetBaseToTheSameBaseKeepsTheEntryAndNotifiesNobody() {
        ReviewScope scope = registry.mint(worktreeSpec("feat/a", Optional.empty()));
        List<String> changed = new ArrayList<>();
        registry.addChangeListener(changed::add);

        ReviewScope same = registry.retargetBase(scope.id(), scope.base(), scope.baseOrigin()).orElseThrow();

        assertSame(scope, same);
        assertEquals(List.of(), changed);
    }

    @Test
    void retargetBaseNeverResurrectsARevokedScope() {
        ReviewScope scope = registry.mint(worktreeSpec("feat/a", Optional.empty()));
        registry.revoke(scope.id());

        assertEquals(Optional.empty(), registry.retargetBase(scope.id(), "origin/main",
                Optional.of(ReviewBase.Origin.PULL_REQUEST)));
        assertEquals(Optional.empty(), registry.byId(scope.id()));
        assertEquals(Optional.empty(), registry.retargetBase(null, "origin/main", Optional.empty()));
    }
}
