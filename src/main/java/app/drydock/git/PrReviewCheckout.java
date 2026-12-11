package app.drydock.git;

import app.drydock.domain.PullRequestTarget;
import app.drydock.git.GhCliService.ReviewPullRequest;
import app.drydock.process.ProcessResult;
import app.drydock.process.ProcessRunner;
import app.drydock.process.ProcessTimeoutException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Materializes a verified PR without updating or resetting any existing worktree. Blocking. */
public final class PrReviewCheckout {
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration WORKTREE_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration FETCH_TIMEOUT = Duration.ofMinutes(5);
    private static final Pattern GITHUB_REMOTE = Pattern.compile(
            "(?:https://github\\.com/|ssh://git@github\\.com/|git@github\\.com:)"
                    + "([A-Za-z0-9_-]+)/([A-Za-z0-9_.-]+?)(?:\\.git)?/?", Pattern.CASE_INSENSITIVE);

    private final Path git;

    public PrReviewCheckout() {
        GitExecutableLocator locator = new GitExecutableLocator();
        git = locator.locate().orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));
    }

    public Optional<String> originRepository(Path root) {
        ProcessResult result = query(root, "remote", "get-url", "origin");
        return result.exitCode() == 0 ? remoteRepository(result.stdout()) : Optional.empty();
    }

    static Optional<String> remoteRepository(String url) {
        var match = GITHUB_REMOTE.matcher(url.strip());
        return match.matches() ? Optional.of("github.com/" + match.group(1) + "/" + match.group(2))
                : Optional.empty();
    }

    /**
     * Sphinx's PR command takes only a number and can fall back to another GitHub remote.
     * Require a matching origin and no conflicting candidate before sending that command.
     */
    public boolean canUseSphinx(Path root, PullRequestTarget target) {
        if (originRepository(root).filter(target.repository()::equalsIgnoreCase).isEmpty()) {
            return false;
        }
        for (String name : checked(query(root, "remote"), "Could not list Git remotes").lines().toList()) {
            String url = checked(query(root, "remote", "get-url", "--", name), "Could not read Git remote");
            if (url.toLowerCase(Locale.ROOT).contains("github.com")
                    && remoteRepository(url).filter(target.repository()::equalsIgnoreCase).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * The linked worktree of {@code root}'s repository that has {@code branch} checked out, if any.
     * Git's own worktree list is the proof that a directory belongs to this checkout; the main
     * worktree is never returned.
     */
    public Optional<Path> worktreeOnBranch(Path root, String branch) {
        return worktreeOnBranch(checked(query(root, "worktree", "list", "--porcelain"),
                "Could not list the project's worktrees"), branch);
    }

    static Optional<Path> worktreeOnBranch(String porcelain, String branch) {
        String ref = "branch refs/heads/" + branch;
        Path entry = null;
        int entries = 0;
        for (String line : porcelain.lines().toList()) {
            if (line.startsWith("worktree ")) {
                entries++;
                entry = Path.of(line.substring("worktree ".length()));
            } else if (entries > 1 && line.equals(ref)) { // the first entry is the main worktree
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    /**
     * Fetches what the PR needs and creates its worktree when there is none, then verifies it.
     * {@code checkCanceled} throws to stop: it runs after every fetch and immediately before the
     * worktree is created, so a cancelled preparation creates no branch or worktree.
     *
     * <p>A directory that exists is a checkout to verify only when it has a {@code .git} entry.
     * Without one it is what a removed worktree left behind: an empty directory is created into,
     * anything else is refused by name and left alone. A registration Git still holds for a
     * worktree whose {@code .git} is gone is pruned before the worktree is added, and a branch
     * the removed worktree left is checked out again only when it is already at the PR head.
     *
     * @return whether this call created the worktree (a cancellation after that keeps it)
     */
    public boolean prepare(Path root, Path worktree, ReviewPullRequest pr, Runnable checkCanceled) {
        // If the registered directory moved, do not let Git discover a surrounding repository.
        if (!samePath(root, topLevel(root))) {
            throw new IllegalStateException(root + " is not the root of the registered Git checkout.");
        }
        boolean create = Files.notExists(worktree, LinkOption.NOFOLLOW_LINKS) || isEmptyDirectory(worktree);
        if (!create) {
            verify(root, worktree, pr);
        }
        String remote = originRepository(root).filter(pr.target().repository()::equalsIgnoreCase).isPresent()
                ? "origin" : "https://" + pr.target().repository() + ".git";
        if (!hasCommit(root, pr.headOid())) {
            fetch(root, remote, "refs/pull/" + pr.target().number() + "/head");
            checkCanceled.run();
            if (!hasCommit(root, pr.headOid())) {
                throw new IllegalStateException("The PR head changed before checkout. Try again.");
            }
        }
        if (!hasCommit(root, pr.baseOid())) {
            fetch(root, remote, pr.baseOid());
            checkCanceled.run();
        }
        // Refuse shallow/unrelated histories instead of leaving the diff to guess a different base.
        checked(query(root, "merge-base", "--end-of-options", pr.baseOid(), pr.headOid()),
                "Could not determine the PR's merge base");
        if (create) {
            checkCanceled.run();
            pruneStaleRegistrations(root);
            addWorktree(root, worktree, pr);
        }
        verify(root, worktree, pr);
        return create;
    }

    /**
     * A removed worktree's registration outlives it when its directory was deleted by hand, or
     * when {@code .git} went but other files stayed. Git then refuses both the path ("missing but
     * already registered") and the branch it still counts as checked out there. Prune clears only
     * registrations whose {@code .git} is gone and that are not locked, and touches no working
     * file; it runs only when Git reports such a registration.
     */
    private void pruneStaleRegistrations(Path root) {
        String registered = checked(query(root, "worktree", "list", "--porcelain"),
                "Could not list the project's worktrees");
        if (registered.lines().anyMatch(line -> line.startsWith("prunable"))) {
            checked(run(root, WORKTREE_TIMEOUT, "worktree", "prune"), "Could not prune the project's stale worktrees");
        }
    }

    /**
     * No branch is ever reset or deleted. A new branch is made with -b (never -B), which
     * atomically refuses a pre-existing one. A branch that already exists is checked out as it
     * stands only when it is at the PR head, where that gives the same checkout -b would; Git
     * itself still refuses one that another worktree has checked out.
     */
    private void addWorktree(Path root, Path worktree, ReviewPullRequest pr) {
        String branch = branch(pr);
        ProcessResult existing = query(root, "rev-parse", "--verify", "--quiet", "--end-of-options",
                "refs/heads/" + branch + "^{commit}");
        if (existing.exitCode() != 0) {
            checked(run(root, WORKTREE_TIMEOUT, "worktree", "add", "-b", branch, "--",
                    worktree.toString(), pr.headOid()), "Could not create the PR review worktree");
        } else if (pr.headOid().equals(existing.stdout().strip())) {
            // The short name: worktree add resolves it to the branch first, whatever tag shares it.
            checked(run(root, WORKTREE_TIMEOUT, "worktree", "add", "--", worktree.toString(), branch),
                    "Could not create the PR review worktree");
        } else {
            throw new IllegalStateException("The branch " + branch + " already exists in " + root
                    + " and is not at the PR head. Drydock does not move or delete it: rename or delete "
                    + "the branch, then start the review again. No review started.");
        }
    }

    private static boolean isEmptyDirectory(Path directory) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.findAny().isEmpty();
        } catch (IOException e) {
            throw new IllegalStateException("Could not read " + directory + ": " + e.getMessage(), e);
        }
    }

    /** Recheck after any picker delay, without mutating the checkout or asking Git for a guessed target. */
    public void verify(Path root, Path worktree, ReviewPullRequest pr) {
        // Every worktree has a .git entry at its top. Asking Git about a directory without one
        // either fails with its raw "not a git repository" or answers for a surrounding repository.
        if (Files.isDirectory(worktree, LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(worktree.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException(worktree + " exists but is not a Git worktree of the project; it "
                    + "looks like what a removed checkout left behind. Remove the directory, then start the "
                    + "review again. No review started.");
        }
        if (Files.isSymbolicLink(worktree) || !Files.isDirectory(worktree) || samePath(root, worktree)
                || !samePath(worktree, topLevel(worktree)) || !samePath(commonDir(root), commonDir(worktree))) {
            throw new IllegalStateException(worktree + " is not a worktree of the registered project.");
        }
        // The full ref: --short would disambiguate against a same-named tag ("heads/pr-17").
        ProcessResult branch = query(worktree, "symbolic-ref", "--quiet", "HEAD");
        if (branch.exitCode() != 0 || !("refs/heads/" + branch(pr)).equals(branch.stdout().strip())) {
            throw new IllegalStateException(worktree + " is not on " + branch(pr) + ". No review started.");
        }
        String head = checked(query(worktree, "rev-parse", "--verify", "HEAD^{commit}"), "Could not read PR checkout HEAD");
        if (!pr.headOid().equals(head)) {
            throw new IllegalStateException(worktree + " is not at the current PR head. No review started.");
        }
        if (!checked(query(worktree, "--no-optional-locks", "status", "--porcelain=v1", "--untracked-files=normal",
                "--ignore-submodules=none"), "Could not check whether the PR worktree is clean").isEmpty()) {
            throw new IllegalStateException(worktree + " has local changes. No review started.");
        }
        // Status cannot see edits to paths whose index flags hide them; refuse rather than clear the flags.
        List<String> hidden = hiddenFromStatus(checked(query(worktree, "ls-files", "-v", "-z"),
                "Could not check the PR worktree's index flags"));
        if (!hidden.isEmpty()) {
            throw new IllegalStateException(worktree + " has " + hidden.size() + " tracked file(s) marked "
                    + "assume-unchanged or skip-worktree (e.g. " + hidden.getFirst() + "), so its local changes "
                    + "cannot be checked. Clear the flags with git update-index --no-assume-unchanged / "
                    + "--no-skip-worktree, or remove the worktree. No review started.");
        }
    }

    /**
     * Paths whose {@code ls-files -v} tag hides working-tree edits from status: a lowercase tag is
     * assume-unchanged, {@code S} is skip-worktree.
     */
    static List<String> hiddenFromStatus(String lsFilesVerbose) {
        List<String> hidden = new ArrayList<>();
        for (String entry : lsFilesVerbose.split("\0")) {
            if (entry.length() > 2 && entry.charAt(1) == ' ') {
                char tag = entry.charAt(0);
                if (Character.isLowerCase(tag) || tag == 'S') {
                    hidden.add(entry.substring(2));
                }
            }
        }
        return List.copyOf(hidden);
    }

    private static String branch(ReviewPullRequest pr) {
        return PrCheckoutService.localBranchFor(pr.target().number());
    }

    private Path topLevel(Path directory) {
        return Path.of(checked(query(directory, "rev-parse", "--show-toplevel"), "Could not locate Git checkout " + directory));
    }

    private Path commonDir(Path directory) {
        return Path.of(checked(query(directory, "rev-parse", "--path-format=absolute", "--git-common-dir"),
                "Could not locate Git metadata for " + directory));
    }

    private static boolean samePath(Path first, Path second) {
        try {
            return Files.isSameFile(first, second);
        } catch (IOException e) {
            throw new IllegalStateException("Could not verify the PR checkout path: " + e.getMessage(), e);
        }
    }

    private boolean hasCommit(Path root, String oid) {
        return query(root, "cat-file", "-e", oid + "^{commit}").exitCode() == 0;
    }

    private void fetch(Path root, String remote, String revision) {
        // No destination ref: transfer the objects, without retargeting the user's branches or FETCH_HEAD.
        checked(run(root, FETCH_TIMEOUT, "fetch", "--no-tags", "--no-write-fetch-head", "--refmap=", "--", remote, revision),
                "Could not fetch " + revision + " for review");
    }

    private ProcessResult query(Path directory, String... args) {
        return run(directory, QUERY_TIMEOUT, args);
    }

    private ProcessResult run(Path directory, Duration timeout, String... args) {
        List<String> command = new ArrayList<>(List.of(git.toString()));
        command.addAll(List.of(args));
        try {
            return ProcessRunner.run(command, directory, timeout);
        } catch (IOException | ProcessTimeoutException e) {
            throw new IllegalStateException("Could not run Git in " + directory + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The PR checkout was interrupted.", e);
        }
    }

    private static String checked(ProcessResult result, String message) {
        if (result.exitCode() != 0) {
            String detail = ProcessRunner.excerpt(result.stderr());
            throw new IllegalStateException(detail.isBlank() ? message : message + ": " + detail);
        }
        return result.stdout().strip();
    }
}
