package app.drydock.git;

import app.drydock.process.OwnerOnlyFiles;
import app.drydock.process.ProcessRunner;
import app.drydock.testing.FakeProgram;
import app.drydock.testing.Hosts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Integration tests against real temporary Git repositories (plan section
 * 22.2), covering exactly the facts {@link GitStatusService} extracts:
 * branch/detached-HEAD state, dirty, and ahead/behind vs. upstream.
 */
class GitStatusServiceTest {

    private final GitStatusService service = new GitStatusService();

    @Test
    void cleanRepositoryIsNotDirtyAndOnBranch(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");

        GitStatus status = getStatus(repo);

        assertEquals(new GitBranchState.OnBranch("main"), status.branch());
        assertFalse(status.dirty());
        assertTrue(status.upstream().isEmpty());
    }

    @Test
    void modifiedTrackedFileIsDirty(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");

        writeFile(repo, "README.md", "hello, modified\n");

        assertTrue(getStatus(repo).dirty());
    }

    @Test
    void untrackedFileIsDirty(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");

        writeFile(repo, "new-file.txt", "new content\n");

        assertTrue(getStatus(repo).dirty());
    }

    @Test
    void repositoryWithNoCommitsReportsBranchAndIsClean(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");

        GitStatus status = getStatus(repo);

        assertEquals(new GitBranchState.OnBranch("main"), status.branch());
        assertFalse(status.dirty());
    }

    @Test
    void repositoryPathContainingSpacesWorks(@TempDir Path tempDir) throws Exception {
        Path repo = Files.createDirectory(tempDir.resolve("my repo with spaces"));
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");

        writeFile(repo, "dirty.txt", "x\n");

        assertTrue(getStatus(repo).dirty());
    }

    @Test
    void nonGitDirectoryThrowsNotAGitRepositoryException(@TempDir Path notARepo) {
        CompletionException completion = assertThrows(CompletionException.class,
                () -> service.getStatus(notARepo).join());
        assertInstanceOf(NotAGitRepositoryException.class, completion.getCause());
        assertTrue(completion.getCause().getMessage().contains(notARepo.toString()));
    }

    @Test
    void missingGitExecutableThrowsGitExecutableNotFoundException(@TempDir Path repo) {
        GitExecutableLocator missingLocator = new GitExecutableLocator(Path.of("/nonexistent/git-does-not-exist"));
        GitStatusService serviceWithMissingGit = new GitStatusService(missingLocator);
        try {
            CompletionException completion = assertThrows(CompletionException.class,
                    () -> serviceWithMissingGit.getStatus(repo).join());
            assertInstanceOf(GitExecutableNotFoundException.class, completion.getCause());
        } finally {
            serviceWithMissingGit.close();
        }
    }

    @Test
    void detachedHeadIsReportedAsDetached(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        String commitOid = runGitCapture(repo, "rev-parse", "HEAD").trim();

        runGit(repo, "checkout", "--detach", commitOid);

        GitStatus status = getStatus(repo);
        assertInstanceOf(GitBranchState.Detached.class, status.branch());
    }

    @Test
    void currentBranchNamesTheCheckedOutBranchAndNothingForADetachedHead(@TempDir Path repo)
            throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "checkout", "-b", "pr-42");

        assertEquals(Optional.of("pr-42"), service.currentBranch(repo).get());

        runGit(repo, "checkout", "--detach", "HEAD");

        assertEquals(Optional.empty(), service.currentBranch(repo).get(),
                "a detached HEAD is an answer (no branch), not a failure");
    }

    /**
     * {@code symbolic-ref --short} disambiguates against tags: on a branch
     * that shares its name with a tag it answers {@code heads/<name>}, which
     * is not the branch name and never matches a pr-<n> alias or a PR's head.
     */
    @Test
    void isAncestorTrueFalseAndBadRef(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "checkout", "-b", "feature");
        writeFile(repo, "B.md", "more\n");
        runGit(repo, "add", "B.md");
        commit(repo, "feature work");

        assertTrue(service.isAncestor(repo, "main", "feature").get(), "main is contained in feature");
        assertFalse(service.isAncestor(repo, "feature", "main").get(), "feature's commit is not on main");
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> service.isAncestor(repo, "no-such-ref", "main").get());
        assertInstanceOf(GitCommandFailedException.class, failure.getCause());
    }

    @Test
    void currentBranchIsTheBranchNameEvenWhenATagSharesIt(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "checkout", "-b", "pr-42");
        runGit(repo, "tag", "pr-42");

        assertEquals(Optional.of("pr-42"), service.currentBranch(repo).get());
    }

    /**
     * Called on the UI thread by the Review board's resolve. After the
     * service's executor is shut down (app shutdown racing a reveal), the
     * submit is rejected; that must arrive as a failed future the caller's
     * handler sees, not an exception thrown into the UI event handler that
     * leaves the board on "Resolving…".
     */
    @Test
    void currentBranchOnAShutDownExecutorIsAFailedFutureNotAThrow(@TempDir Path repo) {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        GitStatusService closed = new GitStatusService(new GitExecutableLocator(), executor);

        CompletableFuture<Optional<String>> branch = closed.currentBranch(repo);

        assertTrue(branch.isCompletedExceptionally());
        CompletionException completion = assertThrows(CompletionException.class, branch::join);
        assertInstanceOf(RejectedExecutionException.class, completion.getCause());
    }

    @Test
    void currentBranchOfANonRepositoryFailsRatherThanReadingAsDetached(@TempDir Path notARepo) {
        CompletionException completion = assertThrows(CompletionException.class,
                () -> service.currentBranch(notARepo).join());
        assertInstanceOf(GitException.class, completion.getCause());
    }

    @Test
    void aheadBehindReportedRelativeToUpstream(@TempDir Path remoteDir, @TempDir Path cloneDir) throws Exception {
        Path remote = remoteDir.resolve("remote.git");
        Files.createDirectory(remote);
        runGit(remote, "init", "--bare", "-b", "main");

        Path work = cloneDir.resolve("work");
        Files.createDirectory(work);
        initRepo(work, "main");
        writeFile(work, "README.md", "hello\n");
        runGit(work, "add", "README.md");
        commit(work, "initial commit");
        runGit(work, "remote", "add", "origin", remote.toString());
        runGit(work, "push", "-u", "origin", "main");

        // One local commit ahead of upstream.
        writeFile(work, "README.md", "hello, again\n");
        runGit(work, "add", "README.md");
        commit(work, "second commit");

        GitStatus status = getStatus(work);
        assertTrue(status.upstream().isPresent());
        assertEquals(1, status.upstream().get().ahead());
        assertEquals(0, status.upstream().get().behind());
    }

    @Test
    void resolveRepositoryRootReturnsTheTopLevelForARepositoryRoot(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");

        Path resolved = service.resolveRepositoryRoot(repo).get();

        assertEquals(repo.toRealPath(), resolved.toRealPath());
    }

    @Test
    void resolveRepositoryRootReturnsTheTopLevelFromASubdirectory(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        Path subdirectory = Files.createDirectories(repo.resolve("src/main"));

        Path resolved = service.resolveRepositoryRoot(subdirectory).get();

        assertEquals(repo.toRealPath(), resolved.toRealPath());
    }

    @Test
    void resolveRepositoryRootRejectsANonGitDirectory(@TempDir Path plainDir) {
        CompletionException completion = assertThrows(CompletionException.class,
                () -> service.resolveRepositoryRoot(plainDir).join());
        assertInstanceOf(NotAGitRepositoryException.class, completion.getCause());
    }

    @Test
    void createWorktreeCreatesDirectoryAndNewBranch(@TempDir Path repoDir, @TempDir Path worktreeParent) throws Exception {
        Path repo = repoDir.resolve("repo");
        Files.createDirectory(repo);
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");

        Path worktreeDir = worktreeParent.resolve("wt/repo-feature");
        Path created = service.createWorktree(repo, worktreeDir, "feat/feature").get();

        assertTrue(Files.isDirectory(created));
        assertTrue(Files.exists(created.resolve("README.md")));
        GitStatus status = getStatus(created);
        assertEquals(new GitBranchState.OnBranch("feat/feature"), status.branch());
        assertFalse(status.dirty());
        assertTrue(runGitCapture(repo, "worktree", "list").contains("feat/feature"));
    }

    @Test
    void createWorktreeFailsWhenBranchAlreadyExists(@TempDir Path repoDir, @TempDir Path worktreeParent) throws Exception {
        Path repo = repoDir.resolve("repo");
        Files.createDirectory(repo);
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "branch", "feat/taken");

        CompletionException completion = assertThrows(CompletionException.class,
                () -> service.createWorktree(repo, worktreeParent.resolve("wt-taken"), "feat/taken").join());
        assertInstanceOf(GitCommandFailedException.class, completion.getCause());
    }

    @Test
    void createWorktreeOnNonGitDirectoryThrowsNotAGitRepositoryException(@TempDir Path notARepo,
                                                                          @TempDir Path worktreeParent) {
        CompletionException completion = assertThrows(CompletionException.class,
                () -> service.createWorktree(notARepo, worktreeParent.resolve("wt"), "feat/x").join());
        assertInstanceOf(NotAGitRepositoryException.class, completion.getCause());
    }

    @Test
    void createWorktreeForksFromAnExplicitStartPoint(@TempDir Path repoDir, @TempDir Path worktreeParent)
            throws Exception {
        Path repo = repoDir.resolve("repo");
        Files.createDirectory(repo);
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "checkout", "-b", "develop");
        writeFile(repo, "develop-only.txt", "develop\n");
        runGit(repo, "add", "develop-only.txt");
        commit(repo, "develop-only commit");
        runGit(repo, "checkout", "main");

        Path worktreeDir = worktreeParent.resolve("wt-from-develop");
        Path created = service.createWorktree(repo, worktreeDir, "feat/from-develop", Optional.of("develop")).get();

        assertTrue(Files.exists(created.resolve("develop-only.txt")));
    }

    /**
     * The btrace regression: {@code origin/HEAD} says {@code master} while
     * every branch is cut from {@code develop}, so a six-file branch used to
     * render as the whole of {@code develop} plus the branch -- over a
     * thousand files. The base must be the branch this checkout forked from,
     * not the repository's nominal default.
     */
    @Test
    void theReviewBaseIsTheIntegrationBranchTheCheckoutForkedFrom(@TempDir Path repo) throws Exception {
        initRepo(repo, "master");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "checkout", "-b", "develop");
        for (int i = 0; i < 3; i++) {
            writeFile(repo, "develop-" + i + ".txt", "d\n");
            runGit(repo, "add", "develop-" + i + ".txt");
            commit(repo, "develop commit " + i);
        }
        runGit(repo, "checkout", "-b", "feat/x");
        writeFile(repo, "feature.txt", "f\n");
        runGit(repo, "add", "feature.txt");
        commit(repo, "the one commit under review");

        assertEquals("develop", service.reviewBase(repo, repo, Optional.empty(), Optional.empty(), "master").get().ref());
    }

    /** A branch cut from the default branch keeps it, even with a develop around. */
    @Test
    void theReviewBaseStaysTheDefaultBranchWhenNothingElseIsCloser(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "branch", "develop");
        runGit(repo, "checkout", "-b", "feat/x");
        writeFile(repo, "feature.txt", "f\n");
        runGit(repo, "add", "feature.txt");
        commit(repo, "the one commit under review");

        assertEquals("main", service.reviewBase(repo, repo, Optional.empty(), Optional.empty(), "main").get().ref());
    }

    /** What GitHub says the branch merges into outranks anything derived locally. */
    @Test
    void aDeclaredPullRequestBaseWinsOverTheLocalGuess(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "branch", "release/2.0");
        runGit(repo, "checkout", "-b", "feat/x");
        writeFile(repo, "feature.txt", "f\n");
        runGit(repo, "add", "feature.txt");
        commit(repo, "the one commit under review");

        assertEquals("release/2.0", service.reviewBase(repo, repo, Optional.of("release/2.0"), Optional.empty(), "main").get().ref());
    }

    /**
     * A PR base with no local branch (the usual case for someone else's
     * repository) resolves to its remote-tracking ref -- a bare name that
     * resolves to nothing would fail the diff outright.
     */
    @Test
    void aPullRequestBaseWithNoLocalBranchResolvesToTheRemoteRef(@TempDir Path tmp) throws Exception {
        Path upstream = tmp.resolve("upstream");
        Files.createDirectory(upstream);
        initRepo(upstream, "main");
        writeFile(upstream, "README.md", "hello\n");
        runGit(upstream, "add", "README.md");
        commit(upstream, "initial commit");
        runGit(upstream, "branch", "develop");
        Path clone = tmp.resolve("clone");
        runGitIn(tmp, "clone", "--quiet", upstream.toString(), clone.toString());

        assertEquals("origin/develop", service.reviewBase(clone, clone, Optional.of("develop"), Optional.empty(), "main").get().ref());
    }

    /**
     * A clone whose upstream {@code develop} moved on after the local
     * {@code develop} was last updated, with a feature branch cut from the
     * NEW upstream tip. Local integration branches go stale as a matter of
     * course in a worktree workflow -- nobody pulls them -- and a base
     * resolved to one diffs in every commit it is missing.
     */
    private Path cloneWithStaleLocalDevelop(Path tmp) throws Exception {
        Path upstream = tmp.resolve("upstream");
        Files.createDirectory(upstream);
        initRepo(upstream, "master");
        writeFile(upstream, "README.md", "hello\n");
        runGit(upstream, "add", "README.md");
        commit(upstream, "initial commit");
        runGit(upstream, "branch", "develop");
        Path clone = tmp.resolve("clone");
        runGitIn(tmp, "clone", "--quiet", upstream.toString(), clone.toString());
        runGit(clone, "branch", "develop", "origin/develop");

        runGit(upstream, "checkout", "develop");
        for (int i = 0; i < 2; i++) {
            writeFile(upstream, "merged-" + i + ".txt", "m\n");
            runGit(upstream, "add", "merged-" + i + ".txt");
            commit(upstream, "someone else's merged work " + i);
        }
        runGit(clone, "fetch", "--quiet", "origin");
        runGit(clone, "checkout", "-b", "feat/x", "origin/develop");
        writeFile(clone, "feature.txt", "f\n");
        runGit(clone, "add", "feature.txt");
        commit(clone, "the one commit under review");
        return clone;
    }

    /**
     * Found live on btrace: local {@code develop} 35 commits behind the
     * branch, {@code origin/develop} 3 -- so the review showed 32 commits
     * that had already landed upstream, matching neither the working tree
     * nor GitHub's diff.
     */
    @Test
    void theReviewBaseIsTheRemoteBranchWhenTheLocalCopyIsStale(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);

        assertEquals("origin/develop", service.reviewBase(clone, clone, Optional.empty(), Optional.empty(), "master").get().ref());
    }

    @Test
    void aLocalReviewDoesNotRefreshTheDefaultBranch(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        Path upstream = tmp.resolve("upstream");
        runGit(upstream, "checkout", "master");
        String before = runGitCapture(clone, "rev-parse", "origin/master").strip();
        advanceUpstream(upstream);

        ReviewBase base = service.reviewBase(clone, clone, Optional.empty(), Optional.empty(), "master").get();

        assertEquals(new ReviewBase("origin/develop", ReviewBase.Origin.FORKED_FROM), base);
        assertEquals(before, runGitCapture(clone, "rev-parse", "origin/master").strip());
    }

    /** The same for a PR's declared base: GitHub diffs against the remote branch, so must this. */
    @Test
    void aPullRequestBaseResolvesToTheRemoteBranchEvenWithAStaleLocalCopy(@TempDir Path tmp)
            throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);

        assertEquals("origin/develop", service.reviewBase(clone, clone, Optional.of("develop"), Optional.empty(), "master").get().ref());
    }

    /**
     * The remote-tracking ref is local state: as stale as the last fetch, and
     * a stale base folds every commit merged upstream since that fetch into
     * the review. A declared base is therefore fetched first, and -- when the
     * PR row carries the base branch's tip commit -- pinned to that exact
     * commit, the one GitHub itself diffs against.
     */
    @Test
    void aLinkedWorktreeReviewFetchesAndPinsTheTipWithoutChangingFetchHead(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        Path checkout = tmp.resolve("worktree");
        runGit(clone, "worktree", "add", "--detach", checkout.toString(), "HEAD");
        Path fetchHead = clone.resolve(".git/FETCH_HEAD");
        String originalFetchHead = Files.readString(fetchHead);
        String tip = advanceUpstream(tmp.resolve("upstream"));

        ReviewBase base = service.reviewBase(clone, checkout, Optional.of("develop"),
                Optional.of(tip), "master").get();

        assertEquals(new ReviewBase(tip, ReviewBase.Origin.PULL_REQUEST), base);
        assertEquals(tip, runGitCapture(clone, "rev-parse", "origin/develop").strip());
        assertEquals(originalFetchHead, Files.readString(fetchHead));
    }

    @Test
    void aRefreshPrefersTheCurrentTrackingTipOverAnOlderListingCommit(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        String listed = runGitCapture(clone, "rev-parse", "origin/develop").strip();
        String tip = advanceUpstream(tmp.resolve("upstream"));

        ReviewBase base = service.reviewBase(clone, clone, Optional.of("develop"), Optional.of(listed), "master").get();

        assertEquals(new ReviewBase("origin/develop", ReviewBase.Origin.PULL_REQUEST), base);
        assertEquals(tip, runGitCapture(clone, "rev-parse", base.ref()).strip());
    }

    /** A fetch that cannot run leaves the last-known ref in place, and the provenance says so. */
    @Test
    void anUnfetchablePullRequestBaseDegradesAndSaysSo(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        runGit(clone, "remote", "set-url", "origin", tmp.resolve("gone").toString());

        ReviewBase base = service.reviewBase(clone, clone, Optional.of("develop"),
                Optional.empty(), "master").get();

        assertEquals("origin/develop", base.ref());
        assertEquals(ReviewBase.Origin.PULL_REQUEST_STALE, base.origin());
    }

    @Test
    void aFailedRefreshStillUsesTheExactLocallyAvailableListingCommit(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        // Distinct from origin/develop, so the assertion distinguishes the pin from last-known state.
        String listed = runGitCapture(clone, "rev-parse", "origin/develop^").strip();
        runGit(clone, "remote", "set-url", "origin", tmp.resolve("gone").toString());

        ReviewBase base = service.reviewBase(clone, clone, Optional.of("develop"), Optional.of(listed), "master").get();

        assertEquals(new ReviewBase(listed, ReviewBase.Origin.PULL_REQUEST_PIN_UNREFRESHED), base);
    }

    @Test
    void aFailedRefreshIsBackedOffWithoutLosingTheStaleOrigin(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        Path upstream = tmp.resolve("upstream");
        String before = runGitCapture(clone, "rev-parse", "origin/develop").strip();
        advanceUpstream(upstream);
        runGit(clone, "remote", "set-url", "origin", tmp.resolve("gone").toString());
        service.reviewBase(clone, clone, Optional.of("develop"), Optional.empty(), "master").get();
        runGit(clone, "remote", "set-url", "origin", upstream.toString());

        ReviewBase base = service.reviewBase(clone, clone, Optional.of("develop"), Optional.empty(), "master").get();

        assertEquals(new ReviewBase("origin/develop", ReviewBase.Origin.PULL_REQUEST_STALE), base);
        assertEquals(before, runGitCapture(clone, "rev-parse", "origin/develop").strip());
    }

    @Test
    void aFailedRefreshOfAnUnknownDeclaredBranchMarksTheHeuristicFallback(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        ReviewBase base = service.reviewBase(clone, clone, Optional.of("no-such-branch"),
                Optional.empty(), "master").get();

        assertEquals(new ReviewBase("origin/develop", ReviewBase.Origin.PULL_REQUEST_FALLBACK), base);
    }

    @Test
    void aRecentSuccessfulFetchIsReusedWithoutEvidenceOfAMissingCommit(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        service.reviewBase(clone, clone, Optional.of("develop"), Optional.empty(), "master").get();
        String before = runGitCapture(clone, "rev-parse", "origin/develop").strip();
        advanceUpstream(tmp.resolve("upstream"));

        ReviewBase base = service.reviewBase(clone, clone, Optional.of("develop"), Optional.empty(), "master").get();

        assertEquals(new ReviewBase("origin/develop", ReviewBase.Origin.PULL_REQUEST), base);
        assertEquals(before, runGitCapture(clone, "rev-parse", "origin/develop").strip());
    }

    @Test
    void aNewlyMissingListedCommitInvalidatesTheRecentSuccess(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        service.reviewBase(clone, clone, Optional.of("develop"), Optional.empty(), "master").get();
        String tip = advanceUpstream(tmp.resolve("upstream"));

        ReviewBase base = service.reviewBase(clone, clone, Optional.of("develop"), Optional.of(tip), "master").get();

        assertEquals(new ReviewBase(tip, ReviewBase.Origin.PULL_REQUEST), base);
    }

    @Test
    void aListedCommitStillMissingAfterRefreshMarksTheTrackingComparisonUnconfirmed(@TempDir Path tmp)
            throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        service.reviewBase(clone, clone, Optional.of("develop"), Optional.empty(), "master").get();
        String tip = advanceUpstream(tmp.resolve("upstream"));

        ReviewBase base = service.reviewBase(clone, clone, Optional.of("develop"),
                Optional.of("1".repeat(tip.length())), "master").get();

        assertEquals(new ReviewBase("origin/develop", ReviewBase.Origin.PULL_REQUEST_UNCONFIRMED), base);
        assertEquals(tip, runGitCapture(clone, "rev-parse", base.ref()).strip(), "a bounded refresh did run");
    }

    @Test
    void aSlowReviewRefreshDoesNotHoldATaskLaunchForTheNormalFetchTimeout(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try (GitStatusService slow = new GitStatusService(slowFetchGit(tmp, "develop"), executor)) {
            CompletableFuture<ReviewBase> review = slow.reviewBase(clone, clone, Optional.of("develop"),
                    Optional.empty(), "master");
            awaitSlowFetch(tmp);

            assertTrue(slow.defaultBranchFork(clone, true).get(10, TimeUnit.SECONDS).fetched());
            assertEquals(new ReviewBase("origin/develop", ReviewBase.Origin.PULL_REQUEST_STALE),
                    review.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void aReviewUsesLastKnownStateRatherThanWaitingBehindOrRacingAnActiveFetch(@TempDir Path tmp) throws Exception {
        Path clone = cloneWithStaleLocalDevelop(tmp);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try (GitStatusService slow = new GitStatusService(slowFetchGit(tmp, "master"), executor)) {
            CompletableFuture<GitStatusService.DefaultBranchFork> launch = slow.defaultBranchFork(clone, true);
            awaitSlowFetch(tmp);

            ReviewBase base = slow.reviewBase(clone, clone, Optional.of("develop"), Optional.empty(), "master")
                    .get(10, TimeUnit.SECONDS);

            assertEquals(new ReviewBase("origin/develop", ReviewBase.Origin.PULL_REQUEST_STALE), base);
            assertFalse(launch.isDone(), "the task fetch is still holding the lock");
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static GitExecutableLocator slowFetchGit(Path tmp, String branch) throws IOException {
        Hosts.assumePosixShell();
        Path wrapper = tmp.resolve("git-wrapper");
        Files.writeString(wrapper, """
                #!/bin/sh
                if [ "$3" = fetch ]; then
                    case "$*" in
                        *:refs/remotes/origin/%s) : > "$0.started"; exec sleep 30 ;;
                    esac
                fi
                exec git "$@"
                """.formatted(branch));
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwx------"));
        return new GitExecutableLocator(wrapper);
    }

    private static void awaitSlowFetch(Path tmp) throws InterruptedException {
        Path started = tmp.resolve("git-wrapper.started");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(started) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(Files.exists(started), "the slow fetch entered the lock");
    }

    private static String advanceUpstream(Path upstream) throws IOException, InterruptedException {
        writeFile(upstream, "upstream-late.txt", "u\n");
        runGit(upstream, "add", "upstream-late.txt");
        commit(upstream, "upstream work after the clone's last fetch");
        return runGitCapture(upstream, "rev-parse", "HEAD").strip();
    }

    /** A repository with no origin remote has nothing to fetch -- the declared base is not called stale for it. */
    @Test
    void aDeclaredPullRequestBaseWithoutAnOriginRemoteIsNotLabeledStale(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "branch", "develop");

        ReviewBase base = service.reviewBase(repo, repo, Optional.of("develop"),
                Optional.empty(), "main").get();

        assertEquals("develop", base.ref());
        assertEquals(ReviewBase.Origin.PULL_REQUEST, base.origin());
    }

    /** An unresolvable declared base falls through to the local answer rather than failing the diff. */
    @Test
    void anUnknownPullRequestBaseFallsBackToTheLocalGuess(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");

        assertEquals("main", service.reviewBase(repo, repo, Optional.of("no-such-branch"), Optional.empty(), "main").get().ref());
    }

    @Test
    void listBranchesReportsEveryLocalBranch(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "branch", "develop");
        runGit(repo, "branch", "feat/x");

        BranchListing listing = service.listBranches(repo).get();

        List<String> names = listing.branches().stream().map(BranchRef::name).toList();
        assertEquals(List.of("develop", "feat/x", "main"), names);
        assertTrue(listing.branches().stream().noneMatch(BranchRef::remote));
        assertTrue(listing.remotes().isEmpty());
    }

    @Test
    void listBranchesIncludesRemotesAndSkipsTheOriginHeadSymref(@TempDir Path tmp) throws Exception {
        Path upstream = tmp.resolve("upstream");
        Files.createDirectory(upstream);
        initRepo(upstream, "main");
        writeFile(upstream, "README.md", "hello\n");
        runGit(upstream, "add", "README.md");
        commit(upstream, "initial commit");
        runGit(upstream, "branch", "feature/x");

        Path clone = tmp.resolve("clone");
        runGitIn(tmp, "clone", upstream.toString(), clone.toString());

        BranchListing listing = service.listBranches(clone).get();

        List<String> names = listing.branches().stream().map(BranchRef::name).toList();
        assertTrue(names.contains("origin/feature/x"), names.toString());
        assertTrue(names.contains("origin/main"), names.toString());
        // refs/remotes/origin/HEAD short-names to "origin" -- it must be
        // dropped as a symref, not survive as a phantom branch.
        assertFalse(names.contains("origin"), names.toString());
        assertEquals(List.of("origin"), listing.remotes());
    }

    @Test
    void changeSummaryReportsCommitsAheadAndPerFileStats(@TempDir Path repoDir, @TempDir Path worktreeParent)
            throws Exception {
        Path repo = repoDir.resolve("repo");
        Files.createDirectory(repo);
        initRepo(repo, "main");
        writeFile(repo, "README.md", "line1\nline2\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");

        Path worktree = service.createWorktree(repo, worktreeParent.resolve("wt"), "feat/change").get();
        writeFile(worktree, "README.md", "line1\nchanged\n");
        writeFile(worktree, "New.java", "class New {}\n");
        runGit(worktree, "add", "README.md", "New.java");
        commit(worktree, "change things");

        GitChangeSummary summary = service.getChangeSummary(worktree, "main").get();

        assertEquals(1, summary.commitsAhead());
        assertEquals(2, summary.files().size());
        GitChangeSummary.ChangedFile added = summary.files().stream()
                .filter(f -> f.path().equals("New.java")).findFirst().orElseThrow();
        assertEquals("A", added.kind());
        GitChangeSummary.ChangedFile modified = summary.files().stream()
                .filter(f -> f.path().equals("README.md")).findFirst().orElseThrow();
        assertEquals("M", modified.kind());
        assertEquals(1, modified.insertions());
        assertEquals(1, modified.deletions());
    }

    @Test
    void addWorktreeForLocalBranchChecksItOutWithoutCreatingARef(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Files.createDirectory(repo);
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "branch", "existing");
        String before = runGitCapture(repo, "rev-parse", "existing").strip();

        Path created = service.addWorktreeForBranch(
                repo, tmp.resolve("wt"), BranchRef.local("existing"), "existing").get();

        assertTrue(Files.exists(created.resolve("README.md")));
        assertEquals("existing", runGitCapture(created, "rev-parse", "--abbrev-ref", "HEAD").strip());
        assertEquals(before, runGitCapture(repo, "rev-parse", "existing").strip());
    }

    @Test
    void addWorktreeForRemoteBranchCreatesATrackingLocalBranch(@TempDir Path tmp) throws Exception {
        Path upstream = tmp.resolve("upstream");
        Files.createDirectory(upstream);
        initRepo(upstream, "main");
        writeFile(upstream, "README.md", "hello\n");
        runGit(upstream, "add", "README.md");
        commit(upstream, "initial commit");
        runGit(upstream, "branch", "feature/x");

        Path clone = tmp.resolve("clone");
        runGitIn(tmp, "clone", upstream.toString(), clone.toString());

        Path created = service.addWorktreeForBranch(
                clone, tmp.resolve("wt"), BranchRef.remote("origin/feature/x"), "feature/x").get();

        assertEquals("feature/x", runGitCapture(created, "rev-parse", "--abbrev-ref", "HEAD").strip());
        assertEquals("origin", runGitCapture(clone, "config", "branch.feature/x.remote").strip());
    }

    @Test
    void addWorktreeForABranchAlreadyCheckedOutFails(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Files.createDirectory(repo);
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");

        // "main" is checked out in the main checkout itself.
        assertThrows(GitCommandFailedException.class, () ->
                service.addWorktreeForBranchBlocking(repo, tmp.resolve("wt"), BranchRef.local("main"), "main"));
    }

    // ---- the refund discriminator: was the child ever started? ----
    //
    // Every arm below reports exit code -1, which is why the exit code
    // cannot be the test. What separates them is whether a process ran:
    // MCP refunds a charged worktree only when nothing can have been
    // created on disk.

    @Test
    void aKilledProcessIsUnknownBecauseTheChildRanBeforeItDied() {
        GitCommandFailedException failure = assertThrows(GitCommandFailedException.class,
                () -> GitStatusService.run(FakeProgram.command("sleep", "30"),
                        new ProcessRunner.Options(null, Duration.ofMillis(200), false, Map.of())));

        assertEquals(-1, failure.exitCode());
        assertEquals(GitCommandFailedException.Outcome.UNKNOWN, failure.outcome());
    }

    @Test
    void anInterruptedWaitIsUnknownBecauseTheChildWasAlreadyRunning() throws Exception {
        AtomicReference<GitCommandFailedException> caught = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                GitStatusService.run(FakeProgram.command("sleep", "30"),
                        new ProcessRunner.Options(null, Duration.ofSeconds(30), false, Map.of()));
            } catch (GitCommandFailedException e) {
                caught.set(e);
            }
        });
        worker.start();
        Thread.sleep(200);
        worker.interrupt();
        worker.join(10_000);

        assertEquals(GitCommandFailedException.Outcome.UNKNOWN, caught.get().outcome());
    }

    @Test
    void aLaunchFailureIsKnownFailedBecauseGitNeverRan(@TempDir Path tmp) {
        // The executable existed at locate()-time and is gone (or was never
        // executable) by the time it is spawned: builder.start() throws and
        // nothing at all happened.
        GitCommandFailedException failure = assertThrows(GitCommandFailedException.class,
                () -> GitStatusService.run(List.of(tmp.resolve("not-an-executable").toString()),
                        new ProcessRunner.Options(null, Duration.ofSeconds(5), false, Map.of())));

        assertEquals(-1, failure.exitCode());
        assertEquals(GitCommandFailedException.Outcome.KNOWN_FAILED, failure.outcome());
    }

    @Test
    void anUncreatableWorktreeParentIsKnownFailedBecauseNothingWasSpawned(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Files.createDirectory(repo);
        initRepo(repo, "main");
        writeFile(repo, "README.md", "hello\n");
        runGit(repo, "add", "README.md");
        commit(repo, "initial commit");
        runGit(repo, "branch", "existing");

        Path readOnly = tmp.resolve("read-only");
        Files.createDirectory(readOnly);
        assumeTrue(OwnerOnlyFiles.posix(readOnly), "makes a directory unwritable through POSIX permissions");
        Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            GitCommandFailedException failure = assertThrows(GitCommandFailedException.class,
                    () -> service.addWorktreeForBranchBlocking(repo, readOnly.resolve("nested/wt"),
                            BranchRef.local("existing"), "existing"));

            assertEquals(-1, failure.exitCode());
            assertEquals("mkdir", failure.command().get(0));
            assertEquals(GitCommandFailedException.Outcome.KNOWN_FAILED, failure.outcome());
        } finally {
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void fetchAllSucceedsAgainstALocalRemote(@TempDir Path tmp) throws Exception {
        Path upstream = tmp.resolve("upstream");
        Files.createDirectory(upstream);
        initRepo(upstream, "main");
        writeFile(upstream, "README.md", "hello\n");
        runGit(upstream, "add", "README.md");
        commit(upstream, "initial commit");

        Path clone = tmp.resolve("clone");
        runGitIn(tmp, "clone", upstream.toString(), clone.toString());
        runGit(upstream, "branch", "added-later");

        service.fetchAll(clone).get();

        assertTrue(service.listBranches(clone).get().branches().stream()
                .anyMatch(branch -> branch.name().equals("origin/added-later")));
    }

    // ---- resolving a ref to a commit ------------------------------------

    /**
     * A verdict is stamped with a COMMIT, never with the branch name a scope
     * carries: recorded against {@code "main"} and compared against
     * {@code "main"}, it could never be stale.
     */
    @Test
    void aBranchNameResolvesToItsCommit(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "a.txt", "one");
        runGit(repo, "add", ".");
        commit(repo, "first");

        String resolved = service.commitForRefBlocking(repo, "main").orElseThrow();

        assertEquals(service.headCommitBlocking(repo).orElseThrow(), resolved);
        assertEquals(40, resolved.length(), "a full sha, not an abbreviation: " + resolved);
    }

    /** Empty, not an exception and not the ref name -- the caller stores "unresolved". */
    @Test
    void anUnknownRefResolvesToNothing(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "a.txt", "one");
        runGit(repo, "add", ".");
        commit(repo, "first");

        assertTrue(service.commitForRefBlocking(repo, "no-such-branch").isEmpty());
    }

    /**
     * A base is a string this service is handed, not one it chose, and a
     * string beginning with {@code -} is an option to git unless
     * {@code --end-of-options} says otherwise -- {@code git rev-parse
     * --verify --git-dir} answers with the repository's git directory rather
     * than refusing. It must resolve to nothing, never to whatever a flag
     * would have printed.
     */
    @Test
    void aRefBeginningWithADashIsReadAsARefNeverAsAnOption(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");
        writeFile(repo, "a.txt", "one");
        runGit(repo, "add", ".");
        commit(repo, "first");

        assertTrue(service.commitForRefBlocking(repo, "--git-dir").isEmpty());
    }

    /**
     * The effective {@code user.name} is what a generated branch's
     * attribution token must reflect. The test fixture injects a command-scope
     * value ({@code Drydock Fixture}), so that is the value the probe must return.
     */
    @Test
    void userNameReadsTheEffectiveValue(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");

        assertEquals(Optional.of("Drydock Fixture"), service.userNameBlocking(repo));
    }

    @Test
    void userNameCompletesOnTheServiceExecutor(@TempDir Path repo) throws Exception {
        initRepo(repo, "main");

        assertEquals(Optional.of("Drydock Fixture"), service.userName(repo).get());
    }

    private GitStatus getStatus(Path repo) throws ExecutionException, InterruptedException {
        CompletableFuture<GitStatus> future = service.getStatus(repo);
        return future.get();
    }

    private static void initRepo(Path repo, String initialBranch) throws IOException, InterruptedException {
        runGit(repo, "init", "-b", initialBranch);
    }

    private static void commit(Path repo, String message) throws IOException, InterruptedException {
        runGit(repo, "-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "-m", message);
    }

    private static void writeFile(Path repo, String name, String content) throws IOException {
        Files.writeString(repo.resolve(name), content);
    }

    private static void runGit(Path repo, String... args) throws IOException, InterruptedException {
        runGitCapture(repo, args);
    }

    private static void runGitIn(Path cwd, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(Arrays.asList(args));
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) {
            throw new IOException("git " + String.join(" ", args) + " failed: " + output);
        }
    }

    private static String runGitCapture(Path repo, String... args) throws IOException, InterruptedException {
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(repo.toString());
        command.addAll(java.util.Arrays.asList(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IOException("git " + String.join(" ", args) + " failed (exit " + exitCode + "): " + output);
        }
        return output;
    }
}
