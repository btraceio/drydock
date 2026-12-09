package app.drydock.intellij.review;

import app.drydock.domain.ManagedSessionId;
import app.drydock.git.GhCliService;
import app.drydock.git.GitStatusService;
import app.drydock.git.ReviewBase;
import app.drydock.process.ProcessResult;
import app.drydock.process.ProcessRunner;
import app.drydock.review.ReviewScope;
import app.drydock.review.ReviewScopeRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The base a review diffs against is re-resolved at review time: a scope
 * minted days ago (or minted through a failed fetch) must not keep diffing
 * against whatever {@code origin/<base>} held then.
 */
class ReviewBaseRefresherTest {

    private static final byte[] SECRET = new byte[32];
    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(60);

    private final GitStatusService git = new GitStatusService();
    private final ReviewScopeRegistry registry = new ReviewScopeRegistry(SECRET);
    private final AtomicInteger ghReads = new AtomicInteger();

    private volatile Optional<CompletableFuture<Optional<GhCliService.OpenPullRequest>>> ghAnswer =
            Optional.empty();

    private final ReviewBaseRefresher.PullRequestDetail detail = (root, number) -> {
        ghReads.incrementAndGet();
        return ghAnswer.get();
    };

    @AfterEach
    void close() {
        git.close();
    }

    @Test
    void aUrlReviewsPinnedBaseNeverRefreshesAgainstTheDefaultRemote(@TempDir Path tmp) throws Exception {
        ReviewScope pinned = registry.mint(ReviewScopeRegistry.spec(ReviewScope.Kind.WORKTREE,
                tmp, Optional.of(tmp.resolve("pr-17")), "a".repeat(40), "pr-17",
                Optional.of(new ReviewScope.PullRequestRef(17, Optional.of("https://github.com/selected/repo/pull/17"))),
                Optional.empty(), Optional.of(ReviewBase.Origin.PULL_REQUEST_PINNED)));
        answerPr(17, "wrong-base", Optional.empty());

        assertSame(pinned, refresher(Duration.ofMinutes(5)).refresh(pinned).get());
        assertEquals(0, ghReads.get());
    }

    @Test
    void aStaleListingPinIsRebasedOntoTheFreshRemoteTip(@TempDir Path tmp) throws Exception {
        Remote remote = remoteWithClone(tmp);
        String oldTip = remote.commitMain("old main commit");
        Path wt = remote.branchWorktree("feat");

        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, remote.cloneDir, Optional.of(wt),
                oldTip, "feat", Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())),
                Optional.empty(), Optional.of(ReviewBase.Origin.PULL_REQUEST_STALE)));

        // The remote moved after the scope was minted; the clone has not fetched yet.
        String newTip = remote.commitUpstream("new main commit");
        assertEquals(oldTip, remote.originMain(), "precondition: the clone's tracking ref is stale");
        answerPr(7, "main", Optional.empty());

        ReviewScope refreshed = refresher(Duration.ofMinutes(5)).refresh(scope).get();

        assertEquals(scope.id(), refreshed.id());
        assertEquals("origin/main", refreshed.base());
        assertEquals(ReviewBase.Origin.PULL_REQUEST, refreshed.baseOrigin().orElseThrow());
        assertEquals("origin/main", registry.byId(scope.id()).orElseThrow().base());
        assertEquals(Optional.empty(), registry.byId(scope.id()).orElseThrow().sessionId());
        assertEquals(newTip, remote.originMain(), "the base the diff resolves is the fresh remote tip");
    }

    @Test
    void aBaseAlreadyAtThePullRequestsDeclaredBranchIsKeptAsTheSameEntry(@TempDir Path tmp) throws Exception {
        Remote remote = remoteWithClone(tmp);
        Path wt = remote.branchWorktree("feat");
        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, remote.cloneDir, Optional.of(wt),
                "origin/main", "feat", Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())),
                Optional.empty(), Optional.of(ReviewBase.Origin.PULL_REQUEST)));
        List<String> changed = new ArrayList<>();
        registry.addChangeListener(changed::add);
        answerPr(7, "main", Optional.empty());

        ReviewScope refreshed = refresher(Duration.ofMinutes(5)).refresh(scope).get();

        assertSame(scope, refreshed, "an unmoved base re-mints nothing");
        assertSame(scope, registry.byId(scope.id()).orElseThrow());
        assertEquals(List.of(), changed, "an unmoved base notifies nobody");
        assertEquals(1, ghReads.get());
    }

    @Test
    void aSessionRebindDuringTheRefreshSurvivesTheRebase(@TempDir Path tmp) throws Exception {
        Remote remote = remoteWithClone(tmp);
        String oldTip = remote.commitMain("old main commit");
        Path wt = remote.branchWorktree("feat");
        ManagedSessionId outgoing = ManagedSessionId.newId();
        ManagedSessionId successor = ManagedSessionId.newId();
        ReviewScope snapshot = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, remote.cloneDir, Optional.of(wt),
                oldTip, "feat", Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())),
                Optional.of(outgoing), Optional.of(ReviewBase.Origin.PULL_REQUEST_STALE)));
        remote.commitUpstream("new main commit");
        CompletableFuture<Optional<GhCliService.OpenPullRequest>> pending = new CompletableFuture<>();
        ghAnswer = Optional.of(pending);

        CompletableFuture<ReviewScope> refreshing = refresher(Duration.ofMinutes(5)).refresh(snapshot);
        registry.rebind(outgoing, successor); // a handoff lands while the PR read is in flight
        pending.complete(Optional.of(pullRequest(7, "main", Optional.empty())));
        ReviewScope refreshed = refreshing.get(GIT_TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        ReviewScope live = registry.byId(snapshot.id()).orElseThrow();
        assertEquals("origin/main", live.base());
        assertEquals(Optional.of(successor), live.sessionId(), "the rebase must not undo the rebind");
        assertEquals(live, refreshed);
    }

    @Test
    void aScopeWithoutAPullRequestRefreshesItsForkBaseAndNeverReadsGh(@TempDir Path tmp) throws Exception {
        Remote remote = remoteWithClone(tmp);
        String oldTip = remote.commitMain("old main commit");
        Path wt = remote.branchWorktree("feat");
        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, remote.cloneDir, Optional.of(wt),
                "origin/main", "feat", Optional.empty(), Optional.empty(),
                Optional.of(ReviewBase.Origin.FORKED_FROM)));
        String newTip = remote.commitUpstream("new main commit");
        assertEquals(oldTip, remote.originMain(), "precondition: the clone's tracking ref is stale");

        ReviewScope refreshed = refresher(Duration.ofMinutes(5)).refresh(scope).get();

        assertEquals(scope.id(), refreshed.id());
        assertEquals("origin/main", refreshed.base());
        assertEquals(Optional.empty(), refreshed.pr(), "the refresh never adds a PR to a local identity");
        assertEquals(0, ghReads.get());
        assertEquals(newTip, remote.originMain(), "an ordinary branch's base is fetched fresh too");
    }

    @Test
    void aLocalScopeWhoseBaseThePullRequestDeclaredReReadsItsSiblingPullRequest(@TempDir Path tmp)
            throws Exception {
        Remote remote = remoteWithClone(tmp);
        String oldTip = remote.commitMain("old main commit");
        Path wt = remote.branchWorktree("feat");
        // An ordinary branch with an open PR: the local scope keeps the PR out
        // of its identity, the PR scope for the same checkout carries it.
        ReviewScope local = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, remote.cloneDir, Optional.of(wt),
                oldTip, "feat", Optional.empty(), Optional.empty(),
                Optional.of(ReviewBase.Origin.PULL_REQUEST_STALE)));
        registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.PR, remote.cloneDir, Optional.of(wt),
                oldTip, "feat", Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())),
                Optional.empty(), Optional.of(ReviewBase.Origin.PULL_REQUEST_STALE)));
        String newTip = remote.commitUpstream("new main commit");
        answerPr(7, "main", Optional.empty());

        ReviewScope refreshed = refresher(Duration.ofMinutes(5)).refresh(local).get();

        assertEquals(local.id(), refreshed.id());
        assertEquals(Optional.empty(), refreshed.pr());
        assertEquals("origin/main", refreshed.base());
        assertEquals(ReviewBase.Origin.PULL_REQUEST, refreshed.baseOrigin().orElseThrow());
        assertEquals(1, ghReads.get());
        assertEquals(newTip, remote.originMain());
    }

    @Test
    void aPullRequestThatNoLongerReadsLeavesTheScopeAlone(@TempDir Path tmp) throws Exception {
        Remote remote = remoteWithClone(tmp);
        String oldTip = remote.commitMain("old main commit");
        Path wt = remote.branchWorktree("feat");
        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, remote.cloneDir, Optional.of(wt),
                oldTip, "feat", Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())),
                Optional.empty(), Optional.empty()));

        ghAnswer = Optional.of(CompletableFuture.completedFuture(Optional.empty()));
        ReviewScope refreshed = refresher(Duration.ofMinutes(5)).refresh(scope).get();
        assertSame(scope, refreshed);

        ghAnswer = Optional.of(CompletableFuture.failedFuture(new IOException("gh down")));
        ReviewScope failed = refresher(Duration.ofMinutes(5)).refresh(scope).get();
        assertSame(scope, failed);
    }

    @Test
    void aSeamThatThrowsSynchronouslyIsAFailedRefreshNotAThrow(@TempDir Path tmp) throws Exception {
        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, tmp, Optional.of(tmp.resolve("wt")),
                "origin/main", "feat", Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())),
                Optional.empty(), Optional.of(ReviewBase.Origin.PULL_REQUEST)));

        ReviewBaseRefresher throwingGh = new ReviewBaseRefresher(git, (root, number) -> {
            throw new IllegalStateException("gh could not start");
        }, registry, Duration.ofMinutes(5));
        assertSame(scope, throwingGh.refresh(scope).get());

        // A closed service rejects every submission synchronously: defaultBranch
        // and reviewBase both throw before any future exists.
        git.close();
        answerPr(7, "main", Optional.empty());
        assertSame(scope, refresher(Duration.ofMinutes(5)).refresh(scope).get());

        ReviewScope local = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, tmp, Optional.of(tmp.resolve("other")),
                "origin/main", "feat", Optional.empty(), Optional.empty(),
                Optional.of(ReviewBase.Origin.FORKED_FROM)));
        assertSame(local, refresher(Duration.ofMinutes(5)).refresh(local).get());
    }

    @Test
    void aRefreshInsideTheTtlWindowDoesNotReadThePullRequestAgain(@TempDir Path tmp) throws Exception {
        Remote remote = remoteWithClone(tmp);
        String oldTip = remote.commitMain("old main commit");
        Path wt = remote.branchWorktree("feat");
        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, remote.cloneDir, Optional.of(wt),
                oldTip, "feat", Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())),
                Optional.empty(), Optional.empty()));
        answerPr(7, "main", Optional.empty());

        ReviewBaseRefresher refresher = refresher(Duration.ofHours(1));
        ReviewScope first = refresher.refresh(scope).get();
        ReviewScope second = refresher.refresh(scope).get();

        assertEquals(1, ghReads.get());
        assertEquals(first, second);
    }

    @Test
    void aTtlHitAnswersTheRegistrysLiveEntryNotTheCachedSnapshot(@TempDir Path tmp) throws Exception {
        ManagedSessionId outgoing = ManagedSessionId.newId();
        ManagedSessionId successor = ManagedSessionId.newId();
        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, tmp, Optional.of(tmp.resolve("wt")),
                "origin/main", "feat", Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())),
                Optional.of(outgoing), Optional.of(ReviewBase.Origin.PULL_REQUEST)));
        ghAnswer = Optional.of(CompletableFuture.completedFuture(Optional.empty()));
        ReviewBaseRefresher refresher = refresher(Duration.ofHours(1));

        refresher.refresh(scope).get();
        registry.rebind(outgoing, successor);
        ReviewScope hit = refresher.refresh(scope).get();

        assertEquals(1, ghReads.get(), "the second call is a TTL hit");
        assertEquals(Optional.of(successor), hit.sessionId());
        assertSame(registry.byId(scope.id()).orElseThrow(), hit);
    }

    @Test
    void concurrentRefreshesOfOneScopeShareOneInFlightRead(@TempDir Path tmp) throws Exception {
        ReviewScope scope = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, tmp, Optional.of(tmp.resolve("wt")),
                "origin/main", "feat", Optional.of(new ReviewScope.PullRequestRef(7, Optional.empty())),
                Optional.empty(), Optional.of(ReviewBase.Origin.PULL_REQUEST)));
        CompletableFuture<Optional<GhCliService.OpenPullRequest>> pending = new CompletableFuture<>();
        ghAnswer = Optional.of(pending);
        ReviewBaseRefresher refresher = refresher(Duration.ofHours(1));

        CompletableFuture<ReviewScope> first = refresher.refresh(scope);
        CompletableFuture<ReviewScope> second = refresher.refresh(scope);
        CompletableFuture<ReviewScope> third = refresher.refresh(scope);
        assertEquals(1, ghReads.get(), "a burst issues one refresh");
        assertFalse(first.isDone());

        pending.complete(Optional.empty());

        assertSame(scope, first.get());
        assertSame(scope, second.get());
        assertSame(scope, third.get());
        refresher.refresh(scope).get();
        assertEquals(1, ghReads.get(), "the completed refresh stands for the TTL");
    }

    @Test
    void expiredStampsAreDroppedRatherThanAccumulating(@TempDir Path tmp) throws Exception {
        ReviewScope a = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, tmp, Optional.of(tmp.resolve("a")),
                "origin/main", "a", Optional.of(new ReviewScope.PullRequestRef(1, Optional.empty())),
                Optional.empty(), Optional.of(ReviewBase.Origin.PULL_REQUEST)));
        ReviewScope b = registry.mint(ReviewScopeRegistry.spec(
                ReviewScope.Kind.WORKTREE, tmp, Optional.of(tmp.resolve("b")),
                "origin/main", "b", Optional.of(new ReviewScope.PullRequestRef(2, Optional.empty())),
                Optional.empty(), Optional.of(ReviewBase.Origin.PULL_REQUEST)));
        assertNotEquals(a.id(), b.id());
        ghAnswer = Optional.of(CompletableFuture.completedFuture(Optional.empty()));
        ReviewBaseRefresher refresher = refresher(Duration.ofMillis(1));

        refresher.refresh(a).get();
        Thread.sleep(10);
        refresher.refresh(b).get();
        assertEquals(1, refresher.stampedScopes(), "a's expired stamp is pruned when b's is written");

        Thread.sleep(10);
        refresher.refresh(b).get();
        assertEquals(3, ghReads.get(), "an expired stamp is no hit");
        assertEquals(1, refresher.stampedScopes());
    }

    @Test
    void aTtlThatIsNotPositiveIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> refresher(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> refresher(Duration.ofSeconds(-1)));
    }

    private ReviewBaseRefresher refresher(Duration ttl) {
        return new ReviewBaseRefresher(git, detail, registry, ttl);
    }

    private void answerPr(int number, String baseRefName, Optional<String> baseRefOid) {
        ghAnswer = Optional.of(CompletableFuture.completedFuture(Optional.of(
                pullRequest(number, baseRefName, baseRefOid))));
    }

    private static GhCliService.OpenPullRequest pullRequest(int number, String baseRefName,
                                                            Optional<String> baseRefOid) {
        return new GhCliService.OpenPullRequest(
                number, "the pull request", "feat", baseRefName, false, Optional.empty(),
                Optional.empty(), false, Set.of(), baseRefOid);
    }

    /** A bare "origin", a clone of it the review runs in, and a second clone that moves the remote. */
    private record Remote(Path remoteDir, Path cloneDir, Path upstreamDir) {
        /** One commit on the clone's main, pushed to the remote; returns the new tip. */
        String commitMain(String message) throws Exception {
            return commitAndPush(cloneDir, message);
        }

        /**
         * One commit pushed to the remote from the second clone, so the review
         * clone's {@code origin/main} stays where its last fetch left it.
         */
        String commitUpstream(String message) throws Exception {
            runGit(upstreamDir, "pull", "--ff-only", "origin", "main");
            return commitAndPush(upstreamDir, message);
        }

        /** What the review clone's {@code origin/main} resolves to now. */
        String originMain() throws Exception {
            return runGit(cloneDir, "rev-parse", "refs/remotes/origin/main").strip();
        }

        Path branchWorktree(String name) throws Exception {
            Path wt = cloneDir.getParent().resolve(name + "-wt");
            runGit(cloneDir, "worktree", "add", "-b", name, wt.toString());
            return wt;
        }

        private static String commitAndPush(Path repo, String message) throws Exception {
            runGit(repo, "checkout", "main");
            Files.writeString(repo.resolve("file-" + System.nanoTime() + ".txt"), message + "\n");
            runGit(repo, "add", ".");
            runGit(repo, "commit", "-m", message);
            runGit(repo, "push", "origin", "main");
            return runGit(repo, "rev-parse", "main").strip();
        }
    }

    private static Remote remoteWithClone(Path tmp) throws Exception {
        Path remoteDir = tmp.resolve("origin.git");
        Files.createDirectories(remoteDir);
        runGit(remoteDir, "init", "--bare", "-b", "main");
        Path clone = cloneOf(tmp, remoteDir, "clone");
        Files.writeString(clone.resolve("README.md"), "hello\n");
        runGit(clone, "add", "README.md");
        runGit(clone, "commit", "-m", "initial commit");
        runGit(clone, "push", "origin", "main");
        Path upstream = cloneOf(tmp, remoteDir, "upstream");
        return new Remote(remoteDir, clone, upstream);
    }

    private static Path cloneOf(Path tmp, Path remoteDir, String name) throws Exception {
        Path clone = tmp.resolve(name);
        runGit(tmp, "clone", remoteDir.toString(), clone.toString());
        runGit(clone, "config", "user.name", "Test");
        runGit(clone, "config", "user.email", "test@example.com");
        return clone;
    }

    /**
     * Runs git through {@link ProcessRunner}: the wait is bounded, and the
     * child is destroyed on timeout or interruption instead of outliving the
     * test.
     */
    private static String runGit(Path repo, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(Arrays.asList(args));
        ProcessResult result = ProcessRunner.run(command,
                new ProcessRunner.Options(null, GIT_TIMEOUT, true, Map.of("GIT_TERMINAL_PROMPT", "0")));
        if (result.exitCode() != 0) {
            throw new IOException("git " + String.join(" ", args) + " failed: "
                    + result.stdout() + result.stderr());
        }
        return result.stdout();
    }
}
