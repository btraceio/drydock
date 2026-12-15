package app.drydock.git;

import app.drydock.domain.PullRequestTarget;
import app.drydock.git.GhCliService.ReviewPullRequest;
import app.drydock.process.ProcessResult;
import app.drydock.process.ProcessRunner;
import app.drydock.process.ProcessTimeoutException;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Materializes a verified PR for review. Blocking.
 *
 * <p>Without a resolution, preparing never mutates an existing checkout: a branch or directory
 * that conflicts with the PR is reported as a {@link ConflictException} for the caller to put to
 * the user. A {@link Resolution} the caller obtained that way is the only thing that authorizes
 * moving or deleting a {@code pr-<n>} branch, resetting a worktree to the PR head, or deleting a
 * worktree and its local changes; uncommitted changes discarded that way survive nowhere (not
 * even a reflog), and the caller's dialog must say so.
 */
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

    /** What the caller may do to an existing branch or checkout that conflicts with the PR. */
    public enum Resolution { REUSE, DELETE }

    /**
     * The user's answer to one conflict: a resolution bound to the kind of conflict it was asked
     * for and to the facts the dialog showed. A decision never answers a different kind of
     * conflict — a reuse the user chose for a behind worktree must not silently reset a stale
     * branch they never saw — and never applies to state that has moved on since the dialog: if
     * the worktree gained changes or the branch moved while the user was deciding, the conflict
     * is thrown again with the new facts. The one exception is inside {@link #prepare}: a DELETE
     * for a behind or dirty worktree also answers a stale branch met while executing the removal,
     * because those Delete dialogs name "its branch".
     */
    public record Decision(ConflictException.Kind kind, Resolution resolution, boolean dirty, boolean diverged) {
        public Decision {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(resolution, "resolution");
        }
    }

    /**
     * An existing branch or directory conflicts with the PR and needs the user's decision. The
     * message is a complete, self-sufficient explanation for a plain error dialog; {@code kind},
     * {@code diverged} and {@code dirty} let a richer dialog say exactly what each resolution
     * loses.
     */
    public static final class ConflictException extends IllegalStateException {
        /** Which existing thing conflicts: a stale branch, a worktree behind or dirty, or leftover files. */
        public enum Kind { STALE_BRANCH, WORKTREE_BEHIND, DIRTY, LEFTOVER_DIRECTORY }

        private final Kind kind;
        private final String branch;
        private final Path worktree;
        private final boolean diverged;
        private final boolean dirty;

        public ConflictException(Kind kind, String branch, Path worktree, boolean diverged, boolean dirty,
                                 String message) {
            super(message);
            this.kind = Objects.requireNonNull(kind, "kind");
            this.branch = branch;
            this.worktree = worktree;
            this.diverged = diverged;
            this.dirty = dirty;
        }

        public Kind kind() { return kind; }

        /** The {@code pr-<n>} branch involved; empty for {@link Kind#LEFTOVER_DIRECTORY}. */
        public Optional<String> branch() { return Optional.ofNullable(branch); }

        public Path worktree() { return worktree; }

        /**
         * The branch tip is not an ancestor of the PR head: moving it to the head loses commits
         * (recoverable only from the branch's reflog). False means the branch is simply an older
         * state of the PR and moving it loses nothing.
         */
        public boolean diverged() { return diverged; }

        /** The worktree has local changes a resolution would discard. */
        public boolean dirty() { return dirty; }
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
     * worktree is created or replaced, so a cancelled preparation leaves the checkout as it was.
     *
     * <p>A directory that exists is a checkout to verify only when it has a {@code .git} entry.
     * Without one it is what a removed worktree left behind: an empty directory is created into,
     * anything else is refused by name and left alone unless the user's decision explicitly
     * deletes it — and only after the fetches and the cancellation point, so a failed or
     * cancelled preparation leaves it as it was. A registration Git still holds for a worktree
     * whose {@code .git} is gone is pruned before the worktree is added, and a branch the removed
     * worktree left is checked out again only when it is already at the PR head — otherwise a
     * {@link ConflictException} asks for a {@link Decision}.
     *
     * @param decision empty to refuse every conflict; otherwise the user's answer to one conflict,
     *        applied only to a conflict of its own kind (a loop of ask-then-retry drives it from
     *        the caller; a mismatch is re-thrown as the conflict, so it gets asked about)
     * @return whether this call created or recreated the worktree (a cancellation after that keeps it)
     */
    public boolean prepare(Path root, Path worktree, ReviewPullRequest pr, Runnable checkCanceled) {
        return prepare(root, worktree, pr, checkCanceled, Optional.empty());
    }

    public boolean prepare(Path root, Path worktree, ReviewPullRequest pr, Runnable checkCanceled,
                           Optional<Decision> decision) {
        Objects.requireNonNull(decision, "decision");
        // If the registered directory moved, do not let Git discover a surrounding repository.
        if (!samePath(root, topLevel(root))) {
            throw new IllegalStateException(root + " is not the root of the registered Git checkout.");
        }
        boolean create = Files.notExists(worktree, LinkOption.NOFOLLOW_LINKS) || isEmptyDirectory(worktree);
        boolean leftover = false;
        if (!create) {
            if (Files.notExists(worktree.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
                // A leftover is never reusable; an explicit DELETE means the user confirmed it.
                if (authorized(decision, ConflictException.Kind.LEFTOVER_DIRECTORY)
                        .filter(resolution -> resolution == Resolution.DELETE).isEmpty()) {
                    throw leftoverConflict(worktree);
                }
                leftover = true;
            } else {
                verifyStructure(root, worktree, pr);
            }
        }
        fetchPr(root, pr, checkCanceled);
        if (create || leftover) {
            checkCanceled.run();
            if (leftover) {
                // Deleted only now, after the fetch and the cancellation point above: a failed or
                // cancelled preparation leaves the directory as it was.
                deleteTree(worktree);
            }
            pruneStaleRegistrations(root);
            addWorktree(root, worktree, pr, decision);
            verify(root, worktree, pr);
            return true;
        }
        boolean recreated = reconcile(root, worktree, pr, checkCanceled, decision);
        verify(root, worktree, pr);
        return recreated;
    }

    /**
     * What the decision authorizes for {@code kind}: a Reuse answers only the kind it was given
     * for; a Delete for a behind or dirty worktree also answers a stale branch met while
     * executing the removal, since those Delete dialogs name "its branch" — a leftover's does
     * not. Empty means the conflict must be thrown for the caller to ask about it.
     */
    private static Optional<Resolution> authorized(Optional<Decision> decision, ConflictException.Kind kind) {
        if (decision.isEmpty()) {
            return Optional.empty();
        }
        Decision given = decision.get();
        if (given.kind() == kind) {
            return Optional.of(given.resolution());
        }
        return given.resolution() == Resolution.DELETE && kind == ConflictException.Kind.STALE_BRANCH
                && (given.kind() == ConflictException.Kind.WORKTREE_BEHIND
                        || given.kind() == ConflictException.Kind.DIRTY)
                ? Optional.of(Resolution.DELETE) : Optional.empty();
    }

    /** The fetch and merge-base checks every preparation needs before it can act on the PR head. */
    private void fetchPr(Path root, ReviewPullRequest pr, Runnable checkCanceled) {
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
     * A new branch is made with -b (never -B), which atomically refuses a pre-existing one. A
     * branch that already exists is checked out as it stands only when it is at the PR head, where
     * that gives the same checkout -b would; Git itself still refuses one that another worktree
     * has checked out. Otherwise the caller's decision decides — a REUSE given for this conflict
     * moves the branch to the PR head (its old tip stays in the reflog), a DELETE deletes it, and
     * with no authorized decision the conflict is reported for the caller to put to the user.
     */
    private void addWorktree(Path root, Path worktree, ReviewPullRequest pr, Optional<Decision> decision) {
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
            String tip = existing.stdout().strip();
            boolean diverged = !isAncestor(root, tip, pr.headOid());
            Optional<Resolution> allowed = authorized(decision, ConflictException.Kind.STALE_BRANCH);
            if (allowed.isEmpty()) {
                throw staleBranchConflict(branch, root, worktree, diverged);
            }
            Decision given = decision.get();
            if (given.diverged() != diverged) {
                // The branch moved while the dialog was open: re-ask with the facts it holds now.
                throw staleBranchConflict(branch, root, worktree, diverged);
            }
            if (allowed.get() == Resolution.REUSE) {
                checked(run(root, WORKTREE_TIMEOUT, "branch", "-f", branch, pr.headOid()),
                        "Could not move the branch " + branch + " to the PR head");
                // The short name: worktree add resolves it to the branch first, whatever tag shares it.
                checked(run(root, WORKTREE_TIMEOUT, "worktree", "add", "--", worktree.toString(), branch),
                        "Could not create the PR review worktree");
            } else {
                checked(run(root, WORKTREE_TIMEOUT, "branch", "-D", branch),
                        "Could not delete the branch " + branch);
                checked(run(root, WORKTREE_TIMEOUT, "worktree", "add", "-b", branch, "--",
                        worktree.toString(), pr.headOid()), "Could not create the PR review worktree");
            }
        }
    }

    private static ConflictException staleBranchConflict(String branch, Path root, Path worktree, boolean diverged) {
        return new ConflictException(ConflictException.Kind.STALE_BRANCH, branch, worktree, diverged, false,
                "The branch " + branch + " already exists in " + root + " and is not at the PR head. Rename or "
                        + "delete the branch, or resolve the conflict when the review offers to. No review started.");
    }

    /**
     * Brings an existing worktree of the project onto the PR head. A worktree already at the head
     * and clean passes through; a dirty one, or one behind the head (the PR moved since the last
     * review), is refused with a {@link ConflictException} unless the caller's decision answers
     * it: REUSE resets it to the PR head — uncommitted changes, tracked or untracked, are gone
     * for good — and DELETE removes the worktree and recreates it fresh, leaving the stale branch
     * a worktree behind a moved PR always has for {@link #addWorktree} to delete under the same
     * decision. Edits hidden by assume-unchanged or skip-worktree flags are never touched: status
     * cannot see them, so no decision can honestly discard them.
     *
     * @return whether the worktree was removed and recreated by this call
     */
    private boolean reconcile(Path root, Path worktree, ReviewPullRequest pr, Runnable checkCanceled,
                              Optional<Decision> decision) {
        State state = state(worktree);
        if (!state.hidden().isEmpty()) {
            throw hiddenRefusal(worktree, state.hidden());
        }
        boolean atHead = pr.headOid().equals(state.head());
        if (atHead && !state.dirty()) {
            return false;
        }
        ConflictException.Kind kind = atHead ? ConflictException.Kind.DIRTY : ConflictException.Kind.WORKTREE_BEHIND;
        boolean diverged = !atHead && !isAncestor(root, state.head(), pr.headOid());
        Optional<Resolution> allowed = authorized(decision, kind);
        if (allowed.isEmpty()) {
            throw behindOrDirtyConflict(worktree, pr, kind, diverged, state.dirty(), atHead);
        }
        Decision given = decision.get();
        if (given.dirty() != state.dirty() || given.diverged() != diverged) {
            // The state moved while the dialog was open (an agent may have edited the checkout, or
            // the branch moved): re-ask with the facts it holds now, before anything is discarded.
            throw behindOrDirtyConflict(worktree, pr, kind, diverged, state.dirty(), atHead);
        }
        if (allowed.get() == Resolution.REUSE) {
            checked(run(worktree, WORKTREE_TIMEOUT, "reset", "--hard", pr.headOid()),
                    "Could not move " + worktree + " to the PR head");
            if (state.dirty()) {
                // status --untracked-files=normal counts untracked files, so the reset alone would
                // not make the worktree clean; removing them is what the user confirmed.
                checked(run(worktree, WORKTREE_TIMEOUT, "clean", "-fd"),
                        "Could not clean " + worktree);
            }
            return false;
        }
        checkCanceled.run();
        checked(run(root, WORKTREE_TIMEOUT, "worktree", "remove", "--force", "--", worktree.toString()),
                "Could not remove the PR review worktree " + worktree);
        pruneStaleRegistrations(root);
        addWorktree(root, worktree, pr, decision);
        return true;
    }

    private static ConflictException behindOrDirtyConflict(Path worktree, ReviewPullRequest pr,
                                                           ConflictException.Kind kind, boolean diverged,
                                                           boolean dirty, boolean atHead) {
        return new ConflictException(kind, branch(pr), worktree, diverged, dirty,
                atHead
                        ? worktree + " has local changes. Discard them (reset --hard) or remove the worktree "
                        + "before the review starts. No review started."
                        : worktree + " is not at the current PR head. No review started.");
    }

    /** HEAD commit, whether status sees local changes, and which index flags hide edits from status. */
    private State state(Path worktree) {
        String head = checked(query(worktree, "rev-parse", "--verify", "HEAD^{commit}"),
                "Could not read PR checkout HEAD");
        boolean dirty = !checked(query(worktree, "--no-optional-locks", "status", "--porcelain=v1",
                "--untracked-files=normal", "--ignore-submodules=none"),
                "Could not check whether the PR worktree is clean").isEmpty();
        List<String> hidden = hiddenFromStatus(checked(query(worktree, "ls-files", "-v", "-z"),
                "Could not check the PR worktree's index flags"));
        return new State(head, dirty, hidden);
    }

    private record State(String head, boolean dirty, List<String> hidden) { }

    private static ConflictException leftoverConflict(Path worktree) {
        return new ConflictException(ConflictException.Kind.LEFTOVER_DIRECTORY, null, worktree, false, false,
                worktree + " exists but is not a Git worktree of the project; it "
                        + "looks like what a removed checkout left behind. Remove the directory, then start the "
                        + "review again. No review started.");
    }

    private static IllegalStateException hiddenRefusal(Path worktree, List<String> hidden) {
        return new IllegalStateException(worktree + " has " + hidden.size() + " tracked file(s) marked "
                + "assume-unchanged or skip-worktree (e.g. " + hidden.getFirst() + "), so its local changes "
                + "cannot be checked. Clear the flags with git update-index --no-assume-unchanged / "
                + "--no-skip-worktree, or remove the worktree. No review started.");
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
        verifyStructure(root, worktree, pr);
        State state = state(worktree);
        if (!pr.headOid().equals(state.head())) {
            throw new ConflictException(ConflictException.Kind.WORKTREE_BEHIND, branch(pr), worktree,
                    !isAncestor(root, state.head(), pr.headOid()), state.dirty(),
                    worktree + " is not at the current PR head. No review started.");
        }
        if (!state.hidden().isEmpty()) {
            throw hiddenRefusal(worktree, state.hidden());
        }
        if (state.dirty()) {
            throw new ConflictException(ConflictException.Kind.DIRTY, branch(pr), worktree, false, true,
                    worktree + " has local changes. Discard them (reset --hard) or remove the worktree "
                            + "before the review starts. No review started.");
        }
    }

    /** The checks that decide whether the directory may be treated as this project's PR worktree at all. */
    private void verifyStructure(Path root, Path worktree, ReviewPullRequest pr) {
        // Every worktree has a .git entry at its top. Asking Git about a directory without one
        // either fails with its raw "not a git repository" or answers for a surrounding repository.
        if (Files.isDirectory(worktree, LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(worktree.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            throw leftoverConflict(worktree);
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

    /** Whether {@code ancestor} is an ancestor of (or equal to) {@code descendant}. */
    private boolean isAncestor(Path root, String ancestor, String descendant) {
        return query(root, "merge-base", "--is-ancestor", "--end-of-options", ancestor, descendant).exitCode() == 0;
    }

    /**
     * Deletes a confirmed leftover directory, files and all, incrementally: entries are removed
     * as the traversal reaches them, never materialized into a list first. A failed delete is a
     * failed preparation. Symbolic links are removed as themselves, never traversed.
     */
    private static void deleteTree(Path directory) {
        try {
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                    if (error != null) {
                        throw error;
                    }
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new IllegalStateException("Could not remove the leftover directory " + directory + ": "
                    + e.getMessage(), e);
        }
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
