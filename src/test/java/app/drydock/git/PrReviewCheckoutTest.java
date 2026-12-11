package app.drydock.git;

import app.drydock.domain.PullRequestTarget;
import app.drydock.git.GhCliService.ReviewPullRequest;
import app.drydock.process.ProcessResult;
import app.drydock.process.ProcessRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrReviewCheckoutTest {
    private static final PullRequestTarget TARGET = new PullRequestTarget("github.com/owner/base", 17);
    private static final Runnable NOT_CANCELED = () -> { };

    @TempDir Path temp;

    @Test
    void fetchesTheSelectedRepositoryWithoutChangingMainOrItsRemote() throws Exception {
        Path upstream = init(temp.resolve("upstream"));
        Path repo = init(temp.resolve("checkout"));
        git(repo, "fetch", upstream.toString(), "main");
        String fork = git(repo, "rev-parse", "FETCH_HEAD");
        git(repo, "reset", "--hard", fork);
        git(upstream, "switch", "-c", "fork-head");
        String head = commit(upstream, "PR change");
        git(upstream, "update-ref", "refs/pull/17/head", head);
        git(upstream, "switch", "main");
        String base = commit(upstream, "change on base");
        git(repo, "remote", "add", "origin", "https://github.com/other/fork.git");
        // Route only the exact selected GitHub repository to the fixture; the origin is a different repo.
        git(repo, "config", "url." + upstream + ".insteadOf", "https://github.com/owner/base.git");
        Path worktree = temp.resolve("worktrees/repo-pr-17");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "Fork PR", base, head);

        PrReviewCheckout checkout = new PrReviewCheckout();
        checkout.prepare(repo, worktree, pr, NOT_CANCELED);
        checkout.prepare(repo, worktree, pr, NOT_CANCELED); // second preparation reuses a clean checkout at the same HEAD

        assertEquals("pr-17", git(worktree, "branch", "--show-current"));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
        assertEquals(fork, git(worktree, "merge-base", base, head));
        assertEquals(fork, git(repo, "rev-parse", "HEAD"));
        assertEquals(fork, git(repo, "rev-parse", "FETCH_HEAD"));
        assertEquals("https://github.com/other/fork.git", git(repo, "remote", "get-url", "origin"));
    }

    @Test
    void dirtyStaleAndWrongBranchWorktreesStayUntouched() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);
        Path untracked = worktree.resolve("my-notes");
        Files.writeString(untracked, "keep me");
        PrReviewCheckout checkout = new PrReviewCheckout();
        assertTrue(assertThrows(IllegalStateException.class,
                () -> checkout.prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, head), NOT_CANCELED))
                .getMessage().contains("local changes"));
        assertEquals("keep me", Files.readString(untracked));
        Files.delete(untracked);
        assertTrue(assertThrows(IllegalStateException.class,
                () -> checkout.prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, base), NOT_CANCELED))
                .getMessage().contains("not at the current PR head"));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
        git(worktree, "switch", "-c", "my-branch");
        assertTrue(assertThrows(IllegalStateException.class,
                () -> checkout.prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, head), NOT_CANCELED))
                .getMessage().contains("not on pr-17"));
        assertEquals("my-branch", git(worktree, "branch", "--show-current"));
    }

    @Test
    void neverResetsAStandingBranchOrUsesAnotherRepositoriesWorktree() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        Path unused = temp.resolve("pr");
        git(repo, "branch", "pr-17", base);
        PrReviewCheckout checkout = new PrReviewCheckout();
        assertThrows(IllegalStateException.class, () -> checkout.prepare(repo, unused, pr, NOT_CANCELED));
        assertFalse(Files.exists(unused));
        assertEquals(base, git(repo, "rev-parse", "pr-17"));
        Path unrelated = init(temp.resolve("other"));
        git(unrelated, "switch", "-c", "pr-17");
        assertThrows(IllegalStateException.class, () -> checkout.prepare(repo, unrelated, pr, NOT_CANCELED));
        assertEquals("pr-17", git(unrelated, "branch", "--show-current"));
    }

    @Test
    void aTagNamedLikeTheBranchDoesNotHideTheCheckedOutBranch() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        git(repo, "tag", "pr-17", base);
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);

        assertFalse(new PrReviewCheckout().prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, head),
                NOT_CANCELED));
    }

    @Test
    void editsHiddenByIndexFlagsRefuseReuseAndKeepTheFlags() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        Files.writeString(repo.resolve("tracked.txt"), "original");
        git(repo, "add", "tracked.txt");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        PrReviewCheckout checkout = new PrReviewCheckout();

        for (String flag : List.of("--assume-unchanged", "--skip-worktree")) {
            git(worktree, "update-index", flag, "tracked.txt");
            Files.writeString(worktree.resolve("tracked.txt"), "edited " + flag);
            assertEquals("", git(worktree, "status", "--porcelain"), "the edit is invisible to status");
            String message = assertThrows(IllegalStateException.class,
                    () -> checkout.prepare(repo, worktree, pr, NOT_CANCELED)).getMessage();
            assertTrue(message.contains("assume-unchanged or skip-worktree") && message.contains("tracked.txt"),
                    message);
            assertEquals("edited " + flag, Files.readString(worktree.resolve("tracked.txt")));
            String tag = git(worktree, "ls-files", "-v", "tracked.txt").substring(0, 1);
            assertTrue(flag.equals("--assume-unchanged") ? tag.equals("h") : tag.equals("S"), tag);
            git(worktree, "update-index", flag.replace("--", "--no-"), "tracked.txt");
            git(worktree, "checkout", "--", "tracked.txt");
        }
        assertFalse(checkout.prepare(repo, worktree, pr, NOT_CANCELED));
    }

    @Test
    void indexTagsThatHideEditsAreRecognized() {
        assertEquals(List.of("a b.txt", "skip"),
                PrReviewCheckout.hiddenFromStatus("H plain\0h a b.txt\0S skip\0M merged\0"));
        assertEquals(List.of(), PrReviewCheckout.hiddenFromStatus(""));
    }

    @Test
    void aCancellationBeforeTheWorktreeIsAddedCreatesNeitherBranchNorWorktree() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);

        assertThrows(CancellationException.class, () -> new PrReviewCheckout().prepare(repo, worktree, pr, () -> {
            throw new CancellationException();
        }));
        assertFalse(Files.exists(worktree));
        assertTrue(ProcessRunner.run(List.of("git", "rev-parse", "--verify", "--quiet", "refs/heads/pr-17"), repo,
                Duration.ofSeconds(30)).exitCode() != 0);
        assertTrue(new PrReviewCheckout().prepare(repo, worktree, pr, NOT_CANCELED));
    }

    @Test
    void theWorktreeOnTheBranchComesFromTheCheckoutsOwnWorktreeList() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String head = commit(repo, "PR change");
        PrReviewCheckout checkout = new PrReviewCheckout();
        assertEquals(Optional.empty(), checkout.worktreeOnBranch(repo, "pr-17"));
        Path worktree = temp.resolve("elsewhere");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);

        assertTrue(Files.isSameFile(worktree, checkout.worktreeOnBranch(repo, "pr-17").orElseThrow()));
        assertEquals(Optional.empty(), PrReviewCheckout.worktreeOnBranch(
                "worktree /main\nHEAD abc\nbranch refs/heads/pr-17\n\nworktree /wt\nHEAD abc\nbranch refs/heads/pr-170\n",
                "pr-17"), "neither the main checkout nor a prefix match is a PR worktree");
    }

    @Test
    void aLeftoverDirectoryThatIsNotACheckoutIsRefusedByNameAndKept() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        Path worktree = temp.resolve("worktrees/repo-pr-17");
        Path leftover = Files.createDirectories(worktree.resolve(".idea")).resolve("workspace.xml");
        Files.writeString(leftover, "<project/>");
        PrReviewCheckout checkout = new PrReviewCheckout();

        String message = assertThrows(IllegalStateException.class,
                () -> checkout.prepare(repo, worktree, pr, NOT_CANCELED)).getMessage();

        assertLeftoverRefusal(message, worktree);
        assertEquals(message, assertThrows(IllegalStateException.class,
                () -> checkout.verify(repo, worktree, pr)).getMessage());
        assertEquals("<project/>", Files.readString(leftover));
        assertFalse(branchExists(repo, "pr-17"), "a refused preparation creates no branch");
        deleteTree(worktree);
        assertTrue(checkout.prepare(repo, worktree, pr, NOT_CANCELED));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
    }

    @Test
    void aRegistrationWhoseDirectoryLostItsGitFileIsPrunedOnceTheLeftoverIsGone() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        Path worktree = temp.resolve("worktrees/repo-pr-17");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);
        Files.delete(worktree.resolve(".git"));
        Path leftover = Files.createDirectories(worktree.resolve(".idea")).resolve("workspace.xml");
        Files.writeString(leftover, "<project/>");
        PrReviewCheckout checkout = new PrReviewCheckout();
        assertTrue(Files.isSameFile(worktree, checkout.worktreeOnBranch(repo, "pr-17").orElseThrow()),
                "Git still lists the stale registration, so this is the directory the review is sent to");

        assertLeftoverRefusal(assertThrows(IllegalStateException.class,
                () -> checkout.prepare(repo, worktree, pr, NOT_CANCELED)).getMessage(), worktree);
        assertEquals("<project/>", Files.readString(leftover));
        assertTrue(git(repo, "worktree", "list", "--porcelain").contains("prunable"),
                "a refusal leaves Git's worktree registrations alone");

        deleteTree(worktree);
        assertTrue(checkout.prepare(repo, worktree, pr, NOT_CANCELED));
        assertEquals("pr-17", git(worktree, "branch", "--show-current"));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
        assertFalse(git(repo, "worktree", "list", "--porcelain").contains("prunable"));
    }

    @Test
    void anEmptyDirectoryIsCreatedInto() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        Path worktree = Files.createDirectories(temp.resolve("worktrees/repo-pr-17"));

        assertTrue(new PrReviewCheckout().prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, head),
                NOT_CANCELED));
        assertEquals("pr-17", git(worktree, "branch", "--show-current"));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
    }

    @Test
    void aBranchLeftByARemovedWorktreeIsReusedOnlyAtThePrHead() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);
        git(repo, "worktree", "remove", worktree.toString());
        git(repo, "tag", "pr-17", base); // a same-named tag must not be what gets checked out
        PrReviewCheckout checkout = new PrReviewCheckout();

        String moved = commit(repo, "the PR moved on");
        String message = assertThrows(IllegalStateException.class, () -> checkout.prepare(repo, worktree,
                new ReviewPullRequest(TARGET, "PR", base, moved), NOT_CANCELED)).getMessage();
        assertTrue(message.contains("pr-17") && message.contains("not at the PR head"), message);
        assertFalse(Files.exists(worktree));
        assertEquals(head, git(repo, "rev-parse", "refs/heads/pr-17"));

        assertTrue(checkout.prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, head), NOT_CANCELED));
        assertEquals("refs/heads/pr-17", git(worktree, "symbolic-ref", "HEAD"));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
    }

    @Test
    void sphinxRequiresAllItsGithubCandidatesToNameTheSelectedRepository() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        git(repo, "remote", "add", "origin", "git@github.com:Owner/Base.git");
        PrReviewCheckout checkout = new PrReviewCheckout();
        assertTrue(checkout.canUseSphinx(repo, TARGET));
        git(repo, "remote", "add", "same-repository", "https://github.com/owner/base.git");
        assertTrue(checkout.canUseSphinx(repo, TARGET));
        git(repo, "remote", "add", "another-fork", "https://github.com/other/base.git");
        assertFalse(checkout.canUseSphinx(repo, TARGET));
        assertEquals(Optional.empty(), PrReviewCheckout.remoteRepository("https://notgithub.com/owner/base.git"));
    }

    private static void assertLeftoverRefusal(String message, Path worktree) {
        assertTrue(message.contains(worktree.toString()) && message.contains("not a Git worktree")
                && message.contains("Remove the directory"), message);
    }

    private static boolean branchExists(Path repo, String branch) throws Exception {
        return ProcessRunner.run(List.of("git", "rev-parse", "--verify", "--quiet", "refs/heads/" + branch), repo,
                Duration.ofSeconds(30)).exitCode() == 0;
    }

    private static void deleteTree(Path directory) throws Exception {
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private static Path init(Path path) throws Exception {
        Files.createDirectory(path);
        git(path, "init", "-b", "main");
        commit(path, "initial");
        return path;
    }

    private static String commit(Path root, String message) throws Exception {
        git(root, "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "--allow-empty", "-m", message);
        return git(root, "rev-parse", "HEAD");
    }

    private static String git(Path root, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        ProcessResult result = ProcessRunner.run(command, root, Duration.ofSeconds(30));
        assertEquals(0, result.exitCode(), () -> command + ": " + result.stderr());
        return result.stdout().strip();
    }
}
