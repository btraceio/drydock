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

    private static Optional<PrReviewCheckout.Decision> stale(PrReviewCheckout.Resolution resolution) {
        return decision(PrReviewCheckout.ConflictException.Kind.STALE_BRANCH, resolution, false, false);
    }

    private static Optional<PrReviewCheckout.Decision> staleDiverged(PrReviewCheckout.Resolution resolution) {
        return decision(PrReviewCheckout.ConflictException.Kind.STALE_BRANCH, resolution, false, true);
    }

    private static Optional<PrReviewCheckout.Decision> behind(PrReviewCheckout.Resolution resolution) {
        return decision(PrReviewCheckout.ConflictException.Kind.WORKTREE_BEHIND, resolution, false, false);
    }

    private static Optional<PrReviewCheckout.Decision> behindDirty(PrReviewCheckout.Resolution resolution) {
        return decision(PrReviewCheckout.ConflictException.Kind.WORKTREE_BEHIND, resolution, true, false);
    }

    private static Optional<PrReviewCheckout.Decision> dirty(PrReviewCheckout.Resolution resolution) {
        return decision(PrReviewCheckout.ConflictException.Kind.DIRTY, resolution, true, false);
    }

    private static Optional<PrReviewCheckout.Decision> leftover(PrReviewCheckout.Resolution resolution) {
        return decision(PrReviewCheckout.ConflictException.Kind.LEFTOVER_DIRECTORY, resolution, false, false);
    }

    private static Optional<PrReviewCheckout.Decision> decision(PrReviewCheckout.ConflictException.Kind kind,
                                                                PrReviewCheckout.Resolution resolution,
                                                                boolean dirty, boolean diverged) {
        return Optional.of(new PrReviewCheckout.Decision(kind, resolution, dirty, diverged));
    }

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
    void dirtyAndBehindWorktreesAreConflictsAWrongBranchIsStillRefused() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);
        Path untracked = worktree.resolve("my-notes");
        Files.writeString(untracked, "keep me");
        PrReviewCheckout checkout = new PrReviewCheckout();

        PrReviewCheckout.ConflictException dirty = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, head), NOT_CANCELED));
        assertEquals(PrReviewCheckout.ConflictException.Kind.DIRTY, dirty.kind());
        assertTrue(dirty.dirty() && !dirty.diverged());
        assertEquals("keep me", Files.readString(untracked));

        PrReviewCheckout.ConflictException behind = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, base), NOT_CANCELED));
        assertEquals(PrReviewCheckout.ConflictException.Kind.WORKTREE_BEHIND, behind.kind());
        assertTrue(behind.dirty());
        assertEquals(head, git(worktree, "rev-parse", "HEAD"), "no resolution, no mutation");

        git(worktree, "switch", "-c", "my-branch");
        assertTrue(assertThrows(IllegalStateException.class,
                () -> checkout.prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, head), NOT_CANCELED))
                .getMessage().contains("not on pr-17"));
        assertEquals("my-branch", git(worktree, "branch", "--show-current"));
    }

    @Test
    void aStandingStaleBranchIsAConflictUntilTheCallerResolvesIt() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        Path unused = temp.resolve("pr");
        git(repo, "branch", "pr-17", base);
        PrReviewCheckout checkout = new PrReviewCheckout();

        PrReviewCheckout.ConflictException stale = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, unused, pr, NOT_CANCELED));
        assertEquals(PrReviewCheckout.ConflictException.Kind.STALE_BRANCH, stale.kind());
        assertFalse(stale.diverged(), "the stale branch is an older state of the PR");
        assertFalse(Files.exists(unused));
        assertEquals(base, git(repo, "rev-parse", "pr-17"), "no resolution, no mutation");

        assertTrue(checkout.prepare(repo, unused, pr, NOT_CANCELED, stale(PrReviewCheckout.Resolution.REUSE)));
        assertEquals(head, git(unused, "rev-parse", "HEAD"));
        assertEquals("pr-17", git(unused, "branch", "--show-current"));

        Path other = init(temp.resolve("unrelated"));
        git(other, "switch", "-c", "pr-17");
        assertThrows(IllegalStateException.class, () -> checkout.prepare(repo, other, pr, NOT_CANCELED));
        assertEquals("pr-17", git(other, "branch", "--show-current"));
    }

    @Test
    void aDivergedStaleBranchIsReportedAsDivergedAndRebuiltOnDelete() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        git(repo, "checkout", "-b", "scratch", base);
        String local = commit(repo, "a local commit");
        git(repo, "branch", "pr-17", local);
        git(repo, "checkout", "main");
        String head = commit(repo, "PR change");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        Path worktree = temp.resolve("pr");
        PrReviewCheckout checkout = new PrReviewCheckout();

        PrReviewCheckout.ConflictException stale = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, worktree, pr, NOT_CANCELED));
        assertEquals(PrReviewCheckout.ConflictException.Kind.STALE_BRANCH, stale.kind());
        assertTrue(stale.diverged(), "the local commit is not part of the PR");

        assertTrue(checkout.prepare(repo, worktree, pr, NOT_CANCELED, staleDiverged(PrReviewCheckout.Resolution.DELETE)));
        assertEquals(head, git(repo, "rev-parse", "pr-17"), "the branch is recreated at the PR head");
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
    }

    @Test
    void reuseOfAStaleBranchHeldByAnotherWorktreeSurfacesGitsRefusal() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        Path holder = temp.resolve("holder");
        git(repo, "worktree", "add", "-b", "pr-17", holder.toString(), base);
        Path worktree = temp.resolve("pr");

        String message = assertThrows(IllegalStateException.class,
                () -> new PrReviewCheckout().prepare(repo, worktree, pr, NOT_CANCELED,
                        stale(PrReviewCheckout.Resolution.REUSE))).getMessage();
        assertTrue(message.contains("pr-17") && message.contains("worktree"), message);
        assertFalse(Files.exists(worktree));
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
        assertEquals(message, assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.verify(repo, worktree, pr)).getMessage());
        assertEquals("<project/>", Files.readString(leftover));
        assertFalse(branchExists(repo, "pr-17"), "a refused preparation creates no branch");
        assertTrue(checkout.prepare(repo, worktree, pr, NOT_CANCELED, leftover(PrReviewCheckout.Resolution.DELETE)));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
        assertEquals("pr-17", git(worktree, "branch", "--show-current"));
    }

    @Test
    void aWorktreeLeftBehindByAMovedPrIsResetOnReuseAndRebuiltOnDelete() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), base);
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        PrReviewCheckout checkout = new PrReviewCheckout();

        PrReviewCheckout.ConflictException behind = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, worktree, pr, NOT_CANCELED));
        assertEquals(PrReviewCheckout.ConflictException.Kind.WORKTREE_BEHIND, behind.kind());
        assertFalse(behind.dirty() || behind.diverged(), "the old head is an ancestor of the new one");

        assertFalse(checkout.prepare(repo, worktree, pr, NOT_CANCELED, behind(PrReviewCheckout.Resolution.REUSE)));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
        assertEquals("pr-17", git(worktree, "branch", "--show-current"));
    }

    @Test
    void aDirtyWorktreeBehindAMovedPrLosesItsChangesOnReuse() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        Files.writeString(repo.resolve("tracked.txt"), "original");
        git(repo, "add", "tracked.txt");
        String oldHead = commit(repo, "PR change");
        String head = commit(repo, "the PR moved on");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), oldHead);
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        PrReviewCheckout checkout = new PrReviewCheckout();
        Files.writeString(worktree.resolve("tracked.txt"), "edited");
        Files.writeString(worktree.resolve("untracked.txt"), "scratch");

        PrReviewCheckout.ConflictException conflict = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, worktree, pr, NOT_CANCELED));
        assertEquals(PrReviewCheckout.ConflictException.Kind.WORKTREE_BEHIND, conflict.kind());
        assertTrue(conflict.dirty());

        assertFalse(checkout.prepare(repo, worktree, pr, NOT_CANCELED, behindDirty(PrReviewCheckout.Resolution.REUSE)));
        assertEquals("original", Files.readString(worktree.resolve("tracked.txt")));
        assertFalse(Files.exists(worktree.resolve("untracked.txt")), "unconfirmed untracked files go too");
        assertEquals("", git(worktree, "status", "--porcelain"));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
    }

    @Test
    void aDirtyWorktreeAtThePrHeadIsResetOnReuse() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        Files.writeString(repo.resolve("tracked.txt"), "original");
        git(repo, "add", "tracked.txt");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        PrReviewCheckout checkout = new PrReviewCheckout();
        Files.writeString(worktree.resolve("tracked.txt"), "edited");
        Files.writeString(worktree.resolve("untracked.txt"), "scratch");

        PrReviewCheckout.ConflictException conflict = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, worktree, pr, NOT_CANCELED));
        assertEquals(PrReviewCheckout.ConflictException.Kind.DIRTY, conflict.kind());

        assertFalse(checkout.prepare(repo, worktree, pr, NOT_CANCELED, dirty(PrReviewCheckout.Resolution.REUSE)));
        assertEquals("original", Files.readString(worktree.resolve("tracked.txt")));
        assertFalse(Files.exists(worktree.resolve("untracked.txt")));
        assertFalse(checkout.prepare(repo, worktree, pr, NOT_CANCELED));
    }

    @Test
    void aDirtyWorktreeAtThePrHeadIsRebuiltOnDelete() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        Files.writeString(repo.resolve("tracked.txt"), "original");
        git(repo, "add", "tracked.txt");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        PrReviewCheckout checkout = new PrReviewCheckout();
        Files.writeString(worktree.resolve("tracked.txt"), "edited");

        assertTrue(checkout.prepare(repo, worktree, pr, NOT_CANCELED, dirty(PrReviewCheckout.Resolution.DELETE)));
        assertEquals("original", Files.readString(worktree.resolve("tracked.txt")));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
    }

    @Test
    void hiddenFlagsStayRefusedWhateverTheResolution() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        Files.writeString(repo.resolve("tracked.txt"), "original");
        git(repo, "add", "tracked.txt");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), head);
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        PrReviewCheckout checkout = new PrReviewCheckout();
        git(worktree, "update-index", "--assume-unchanged", "tracked.txt");
        Files.writeString(worktree.resolve("tracked.txt"), "edited");

        for (Optional<PrReviewCheckout.Decision> decision : List.of(Optional.<PrReviewCheckout.Decision>empty(),
                stale(PrReviewCheckout.Resolution.REUSE), stale(PrReviewCheckout.Resolution.DELETE))) {
            String message = assertThrows(IllegalStateException.class,
                    () -> checkout.prepare(repo, worktree, pr, NOT_CANCELED, decision)).getMessage();
            assertTrue(message.contains("assume-unchanged or skip-worktree") && message.contains("tracked.txt"),
                    message);
            assertEquals("edited", Files.readString(worktree.resolve("tracked.txt")));
        }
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
    void aDecisionWhoseFactsHaveMovedIsReAskedNotApplied() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        PrReviewCheckout checkout = new PrReviewCheckout();

        // The dialog was answered for a clean behind worktree; it gained changes since.
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), base);
        String moved = commit(repo, "the PR moved on");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, moved);
        Files.writeString(worktree.resolve("notes.txt"), "keep me");

        PrReviewCheckout.ConflictException reAsk = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, worktree, pr, NOT_CANCELED, behind(PrReviewCheckout.Resolution.REUSE)));
        assertEquals(PrReviewCheckout.ConflictException.Kind.WORKTREE_BEHIND, reAsk.kind());
        assertTrue(reAsk.dirty(), "the dialog is re-asked with the changes it now sees");
        assertEquals("keep me", Files.readString(worktree.resolve("notes.txt")),
                "nothing discarded without a matching answer");
    }

    @Test
    void aStaleBranchDecisionWhoseDivergedFactMovedIsReAsked() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        PrReviewCheckout checkout = new PrReviewCheckout();

        // The branch matched the diverged=false dialog; commits landed on it since.
        git(repo, "branch", "pr-17", head);
        git(repo, "checkout", "-b", "scratch", head);
        String local = commit(repo, "a local commit");
        git(repo, "update-ref", "refs/heads/pr-17", local);
        git(repo, "checkout", "main");
        Path unused = temp.resolve("pr");

        PrReviewCheckout.ConflictException moved = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, unused, pr, NOT_CANCELED, stale(PrReviewCheckout.Resolution.REUSE)));
        assertEquals(PrReviewCheckout.ConflictException.Kind.STALE_BRANCH, moved.kind());
        assertTrue(moved.diverged(), "the dialog is re-asked with the divergence it now sees");
        assertFalse(Files.exists(unused));
        assertEquals(local, git(repo, "rev-parse", "refs/heads/pr-17"),
                "the mismatched decision did not move the branch");
    }

    @Test
    void aLeftoverRequiresAnExplicitDeleteDecision() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        Path worktree = temp.resolve("worktrees/repo-pr-17");
        Files.createDirectories(worktree.resolve(".idea"));
        Files.writeString(worktree.resolve(".idea/workspace.xml"), "<project/>");

        assertThrows(PrReviewCheckout.ConflictException.class,
                () -> new PrReviewCheckout().prepare(repo, worktree, pr, NOT_CANCELED,
                        leftover(PrReviewCheckout.Resolution.REUSE)));
        assertEquals("<project/>", Files.readString(worktree.resolve(".idea/workspace.xml")),
                "REUSE never means delete for a leftover");
        assertTrue(new PrReviewCheckout().prepare(repo, worktree, pr, NOT_CANCELED,
                leftover(PrReviewCheckout.Resolution.DELETE)));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
    }

    @Test
    void aCancellationBeforeTheDestructiveStepLeavesTheCheckoutAsItWas() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), base);
        Files.writeString(worktree.resolve("scratch.txt"), "keep me");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);

        // The cancel point sits before the removal, so a cancelled delete-recreate keeps everything.
        assertThrows(CancellationException.class, () -> new PrReviewCheckout().prepare(repo, worktree, pr,
                () -> { throw new CancellationException(); }, behindDirty(PrReviewCheckout.Resolution.DELETE)));
        assertEquals("keep me", Files.readString(worktree.resolve("scratch.txt")));
        assertEquals(base, git(worktree, "rev-parse", "HEAD"));
        assertTrue(branchExists(repo, "pr-17"));
    }

    @Test
    void aDecisionAnswersOnlyTheConflictKindItWasGivenFor() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);
        PrReviewCheckout checkout = new PrReviewCheckout();

        Path unused = temp.resolve("pr");
        git(repo, "branch", "pr-17", base);
        // A REUSE the user chose for a behind worktree must not silently move a stale branch.
        PrReviewCheckout.ConflictException stale = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, unused, pr, NOT_CANCELED, behind(PrReviewCheckout.Resolution.REUSE)));
        assertEquals(PrReviewCheckout.ConflictException.Kind.STALE_BRANCH, stale.kind());
        assertFalse(Files.exists(unused));
        assertEquals(base, git(repo, "rev-parse", "pr-17"), "the mismatched decision did not touch the branch");

        // And a DELETE chosen for a stale branch must not silently delete a leftover directory.
        Path leftover = temp.resolve("leftover");
        Files.createDirectories(leftover.resolve(".idea"));
        Files.writeString(leftover.resolve(".idea/workspace.xml"), "<project/>");
        PrReviewCheckout.ConflictException kept = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, leftover, pr, NOT_CANCELED, stale(PrReviewCheckout.Resolution.DELETE)));
        assertEquals(PrReviewCheckout.ConflictException.Kind.LEFTOVER_DIRECTORY, kept.kind());
        assertEquals("<project/>", Files.readString(leftover.resolve(".idea/workspace.xml")),
                "the mismatched decision did not delete anything");
    }

    @Test
    void aDeleteForABehindWorktreeAlsoRemovesItsStaleBranch() throws Exception {
        Path repo = init(temp.resolve("checkout"));
        String base = git(repo, "rev-parse", "HEAD");
        String head = commit(repo, "PR change");
        Path worktree = temp.resolve("pr");
        git(repo, "worktree", "add", "-b", "pr-17", worktree.toString(), base);
        ReviewPullRequest pr = new ReviewPullRequest(TARGET, "PR", base, head);

        // The Delete dialog promises "remove the checkout and its branch": one answer covers both.
        assertTrue(new PrReviewCheckout().prepare(repo, worktree, pr, NOT_CANCELED,
                behind(PrReviewCheckout.Resolution.DELETE)));
        assertEquals(head, git(worktree, "rev-parse", "HEAD"));
        assertEquals("pr-17", git(worktree, "branch", "--show-current"));
        assertEquals(head, git(repo, "rev-parse", "refs/heads/pr-17"));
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
        PrReviewCheckout.ConflictException conflict = assertThrows(PrReviewCheckout.ConflictException.class,
                () -> checkout.prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, moved), NOT_CANCELED));
        assertEquals(PrReviewCheckout.ConflictException.Kind.STALE_BRANCH, conflict.kind());
        assertTrue(conflict.getMessage().contains("pr-17") && conflict.getMessage().contains("not at the PR head"));
        assertFalse(Files.exists(worktree));
        assertEquals(head, git(repo, "rev-parse", "refs/heads/pr-17"), "no resolution, no mutation");

        assertTrue(checkout.prepare(repo, worktree, new ReviewPullRequest(TARGET, "PR", base, moved), NOT_CANCELED,
                stale(PrReviewCheckout.Resolution.REUSE)));
        assertEquals("refs/heads/pr-17", git(worktree, "symbolic-ref", "HEAD"));
        assertEquals(moved, git(worktree, "rev-parse", "HEAD"));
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
