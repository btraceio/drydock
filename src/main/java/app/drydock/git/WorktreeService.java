package app.drydock.git;

import app.drydock.process.OwnerOnlyFiles;
import app.drydock.process.ProcessResult;
import app.drydock.process.ProcessRunner;
import app.drydock.process.ProcessTimeoutException;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * Discovers and removes git worktrees for a repository by invoking the
 * installed {@code git} executable (worktree handoff, section B
 * "Discovering worktrees"): {@link #list(Path)} wraps
 * {@code git worktree list --porcelain} so the sidebar can show every
 * worktree on disk -- including ones created outside this application --
 * and {@link #remove(Path, Path, Optional)} performs the one-click delete
 * of an <em>unopened</em> worktree ({@code git worktree remove} +
 * {@code git branch -D}), guarded off the main checkout and falling back
 * to {@code --force} only for refusals that cannot cost the user work
 * (see {@link #mayRetryWithForce}). {@link #merge(Path, String, MergeTarget)}
 * runs {@code git merge --no-ff} and then {@link #verifyMerge} inspects the
 * repository to establish what actually happened, rather than inferring
 * success from git's exit code: an exit code cannot distinguish a real
 * merge from an agent's {@code checkout <branch>} or {@code reset --hard}
 * while resolving a conflict, and getting that wrong is what would let the
 * caller delete a branch that still held the only copy of the work.
 *
 * <p>Mirrors {@link GitStatusService}'s process/executor style: argument
 * lists (never a shell string), all work on a background virtual-thread
 * executor, {@link CompletableFuture} results, package-private blocking
 * forms for tests.</p>
 */
public final class WorktreeService implements AutoCloseable {

    private static final Logger LOG = System.getLogger(WorktreeService.class.getName());

    /** List/remove are quick local operations; a hung git must not park futures forever. */
    private static final Duration PROCESS_TIMEOUT = Duration.ofSeconds(15);

    /**
     * A merge is not a status query: a slow {@code pre-merge-commit} hook, a
     * large tree, or submodule checkouts can all run well past
     * {@link #PROCESS_TIMEOUT} (AGENTS.md: "short for status/query commands,
     * long for clone-scale work"). Matches {@code GitStatusService}'s
     * {@code FETCH_TIMEOUT}.
     */
    private static final Duration MERGE_PROCESS_TIMEOUT = Duration.ofMinutes(2);

    private final GitExecutableLocator locator;
    private final ExecutorService executor;
    private final boolean ownsExecutor;

    /**
     * Told after a worktree removal <em>actually succeeded</em> (spec
     * docs/superpowers/specs/2026-10-08-lsp-tier3-usage-resolution.md, §5:
     * the worktree's ~/.drydock/lsp/&lt;slug&gt; cache is deleted when the
     * worktree is deleted). Fires on this service's background executor
     * thread -- never the UI thread -- with the {@link #canonical(Path)
     * canonical} form of the removed path, and never on any failed
     * removal: a listener must not be able to observe a worktree that is
     * still on disk, and a refusal must not be mistaken for a removal.
     */
    @FunctionalInterface
    public interface RemovalListener {

        /** Called only after the worktree is gone (removed, or already gone when asked). */
        void worktreeRemoved(Path repositoryRoot, Path worktreePath);
    }

    private final List<RemovalListener> removalListeners = new CopyOnWriteArrayList<>();

    /**
     * One worktree of a repository as reported by
     * {@code git worktree list --porcelain}. The first entry git prints is
     * always the main checkout ({@link #mainCheckout()}); a detached or
     * bare entry has no {@link #branch()}. A {@link #prunable()} entry's
     * directory is gone from disk but still owns its branch, and a
     * {@link #locked()} one refuses removal (its {@link #lockReason()} is
     * git's recorded explanation, when it gave one) -- both still block
     * {@code git worktree add} on that branch.
     */
    public record Worktree(Path path, Optional<String> branch, boolean mainCheckout, boolean detached,
                           boolean prunable, boolean locked, Optional<String> lockReason, boolean merged) {

        /**
         * Reconstructs this worktree with a different {@code merged} flag;
         * every other field is carried unchanged. Used by {@code listBlocking}
         * to stamp merge-ness (computed from the main checkout's branch)
         * onto the pure {@code parse} result.
         */
        public Worktree withMerged(boolean newMerged) {
            return new Worktree(path, branch, mainCheckout, detached, prunable, locked, lockReason, newMerged);
        }
    }

    /**
     * The main checkout's merge-relevant state, captured in one pass
     * immediately before a merge is attempted, and again afterwards to
     * decide what actually happened.
     *
     * <p>{@link #baseBranch()} is empty when HEAD is detached -- a merge
     * committed there is reachable only from the reflog once the source
     * branch is deleted, so it is a refusal, not a label. {@link
     * #branchTipOid()} is empty when the branch is gone. {@link
     * #inProgress()} is what keeps a merge the <em>user</em> left open from
     * being mistaken for one of ours: our own {@code git merge} exits 128
     * ("Merging is not possible because you have unmerged files") while
     * {@code MERGE_HEAD} sits there from their merge.</p>
     */
    public record MergeTarget(Optional<String> baseBranch, String baseHeadOid,
                              Optional<String> branchTipOid, InProgress inProgress) {

        /** A sequencer operation already running in the main checkout. */
        public enum InProgress { NONE, MERGE, REBASE, CHERRY_PICK, REVERT, BISECT }
    }

    public WorktreeService() {
        this(new GitExecutableLocator());
    }

    public WorktreeService(GitExecutableLocator locator) {
        this(locator, Executors.newVirtualThreadPerTaskExecutor(), true);
    }

    /** For tests/callers that want to supply their own executor (and own its shutdown). */
    public WorktreeService(GitExecutableLocator locator, ExecutorService executor) {
        this(locator, executor, false);
    }

    private WorktreeService(GitExecutableLocator locator, ExecutorService executor, boolean ownsExecutor) {
        this.locator = locator;
        this.executor = executor;
        this.ownsExecutor = ownsExecutor;
    }

    /**
     * Registers a listener told after every successful worktree removal
     * ({@link #remove}/{@link #removeForced}); see {@link RemovalListener}.
     * No unsubscribe: a listener lives for the owning component's lifetime.
     */
    public void addRemovalListener(RemovalListener listener) {
        removalListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * Runs on this service's executor thread, strictly after the removal
     * succeeded. A listener that throws must not turn that success into a
     * failed future (the worktree IS gone), so each listener is isolated
     * and its failure logged, never propagated.
     */
    private void notifyWorktreeRemoved(Path repositoryRoot, Path worktreePath) {
        Path removed = canonical(worktreePath);
        for (RemovalListener listener : removalListeners) {
            try {
                listener.worktreeRemoved(repositoryRoot, removed);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "a worktree-removal listener failed for " + removed, e);
            }
        }
    }

    /**
     * Lists every worktree of the repository at {@code repositoryRoot} on
     * this service's background executor. The returned future completes
     * exceptionally with a {@link GitException} (wrapped in a
     * {@link java.util.concurrent.CompletionException}) on any failure.
     */
    public CompletableFuture<List<Worktree>> list(Path repositoryRoot) {
        return CompletableFuture.supplyAsync(() -> listBlocking(repositoryRoot), executor);
    }

    /** Bounded wait for {@code git worktree list} when resolving a main checkout. */
    private static final long MAIN_CHECKOUT_TIMEOUT_SECONDS = 15;

    /**
     * The main checkout of the repository {@code root} belongs to, through
     * {@code git worktree list}: the root itself for a main checkout, empty
     * when git cannot tell (the folder is gone, or it is not a repository).
     * Blocks at most {@value #MAIN_CHECKOUT_TIMEOUT_SECONDS} seconds; call
     * it off the UI thread.
     */
    public Optional<Path> mainCheckout(Path root) {
        try {
            return list(root).get(MAIN_CHECKOUT_TIMEOUT_SECONDS, TimeUnit.SECONDS).stream()
                    .filter(Worktree::mainCheckout)
                    .map(Worktree::path)
                    .findFirst();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            LOG.log(Level.DEBUG, () -> "No main checkout for " + root + ": " + e);
            return Optional.empty();
        }
    }

    /**
     * Synchronous form, exposed package-private so tests can assert on the
     * thrown exception type directly instead of unwrapping a
     * {@code CompletionException}. Must never be called from the UI
     * application thread.
     */
    List<Worktree> listBlocking(Path repositoryRoot) {
        Path git = locator.locate()
                .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));

        List<String> command = List.of(
                git.toString(), "-C", repositoryRoot.toString(),
                "worktree", "list", "--porcelain");

        ProcessResult result = run(command);
        if (result.exitCode() != 0) {
            if (result.stderr().toLowerCase(Locale.ROOT).contains("not a git repository")) {
                throw new NotAGitRepositoryException(repositoryRoot);
            }
            throw new GitCommandFailedException(command, result.exitCode(), ProcessRunner.excerpt(result.stderr()));
        }
        return stampMerged(git, repositoryRoot, parse(result.stdout()));
    }

    /**
     * Marks each non-main worktree whose branch is reachable from the main
     * checkout's branch as {@link Worktree#merged() merged}, so the sidebar's
     * stale bucket can offer them for the Clean action. A merged branch is one
     * whose tip is an ancestor of the base; {@code git branch --merged <base>}
     * lists exactly those. Best-effort: a detached main checkout (no base),
     * an unknown base, or any git failure yields no merged marks -- the
     * worktree simply stays in the open bucket rather than failing
     * discovery.
     */
    private static List<Worktree> stampMerged(Path git, Path repositoryRoot, List<Worktree> parsed) {
        if (parsed.isEmpty()) {
            return parsed;
        }
        Optional<String> base = parsed.get(0).branch();
        if (base.isEmpty() || base.get().isBlank()) {
            return parsed;
        }
        Set<String> merged = mergedBranchesBlocking(git, repositoryRoot, base.get());
        if (merged.isEmpty()) {
            return parsed;
        }
        List<Worktree> stamped = new ArrayList<>();
        for (Worktree worktree : parsed) {
            boolean isMerged = !worktree.mainCheckout()
                    && worktree.branch().isPresent()
                    && merged.contains(worktree.branch().get());
            stamped.add(isMerged ? worktree.withMerged(true) : worktree);
        }
        return List.copyOf(stamped);
    }

    /**
     * Runs {@code git branch --merged <base>} and returns the branch names
     * whose tips are reachable from {@code base}. Returns an empty set for
     * any failure (unknown base, git unavailable, non-zero exit) so a bad
     * call degrades to "nothing merged" rather than failing the whole
     * worktree list.
     */
    private static Set<String> mergedBranchesBlocking(Path git, Path repositoryRoot, String base) {
        List<String> command = List.of(
                git.toString(), "-C", repositoryRoot.toString(),
                "branch", "--merged", "--end-of-options", base);
        ProcessResult result;
        try {
            result = run(command);
        } catch (RuntimeException e) {
            return Set.of();
        }
        if (result.exitCode() != 0) {
            return Set.of();
        }
        Set<String> merged = new HashSet<>();
        for (String line : result.stdout().split("\n", -1)) {
            String name = line.strip();
            if (name.startsWith("* ")) {
                name = name.substring(2).strip();
            }
            if (!name.isEmpty() && !name.contains(" ")) {
                merged.add(name);
            }
        }
        return merged;
    }

    /**
     * Deletes the worktree at {@code worktreePath} and (when known) its
     * branch in one step: {@code git worktree remove <path>} followed by
     * {@code git branch -D <branch>} (worktree handoff: the one-click 🗑
     * on an <em>unopened</em> row -- the only bare worktree operations the
     * application runs directly besides creation; a worktree with a live
     * session is instead cleaned up by Claude via the Finish hand-off).
     *
     * <p>Refuses the repository's main checkout: the future completes
     * exceptionally with an {@link IllegalArgumentException} when
     * {@code worktreePath} is the main checkout itself.</p>
     */
    public CompletableFuture<Void> remove(Path repositoryRoot, Path worktreePath, Optional<String> branch) {
        return CompletableFuture.supplyAsync(() -> {
            removeBlocking(repositoryRoot, worktreePath, branch, false);
            notifyWorktreeRemoved(repositoryRoot, worktreePath);
            return null;
        }, executor);
    }

    /**
     * As {@link #remove}, but removes with {@code --force} up front,
     * discarding any uncommitted work in the worktree. Only for a
     * user-confirmed retry after {@link #remove} failed with a
     * {@link WorktreeNotCleanException}; still refuses the main checkout.
     */
    public CompletableFuture<Void> removeForced(Path repositoryRoot, Path worktreePath, Optional<String> branch) {
        return CompletableFuture.supplyAsync(() -> {
            removeBlocking(repositoryRoot, worktreePath, branch, true);
            notifyWorktreeRemoved(repositoryRoot, worktreePath);
            return null;
        }, executor);
    }

    /**
     * Removes with one {@code --force}: uncommitted work is discarded, but
     * a deliberate worktree lock is still honored. This is the bulk-cleanup
     * path after a user accepted local-change loss, not lock removal.
     */
    public CompletableFuture<Void> removeDiscardingChanges(Path repositoryRoot, Path worktreePath,
                                                            Optional<String> branch) {
        return CompletableFuture.supplyAsync(() -> {
            removeBlocking(repositoryRoot, worktreePath, branch, ForceMode.DIRTY);
            notifyWorktreeRemoved(repositoryRoot, worktreePath);
            return null;
        }, executor);
    }

    /**
     * Clears the repository's stale worktree entries ({@code git worktree
     * prune}): an entry is prunable when its directory is already gone from
     * disk, so pruning touches git metadata only -- never a working tree,
     * and never the main checkout. It takes no per-worktree argument
     * because git's prune has no per-worktree form: it clears every
     * prunable entry in one pass. The branches those entries held are kept
     * -- they outlive their worktrees, and deleting one would be a
     * destructive act with no data left to confirm against.
     */
    public CompletableFuture<Void> prune(Path repositoryRoot) {
        return CompletableFuture.supplyAsync(() -> {
            pruneBlocking(repositoryRoot);
            return null;
        }, executor);
    }

    /** Synchronous form of {@link #prune}, package-private for tests. */
    void pruneBlocking(Path repositoryRoot) {
        Path git = locator.locate()
                .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));
        List<String> command = List.of(
                git.toString(), "-C", repositoryRoot.toString(),
                "worktree", "prune");
        ProcessResult result = run(command);
        if (result.exitCode() != 0) {
            if (result.stderr().toLowerCase(Locale.ROOT).contains("not a git repository")) {
                throw new NotAGitRepositoryException(repositoryRoot);
            }
            throw new GitCommandFailedException(command, result.exitCode(), ProcessRunner.excerpt(result.stderr()));
        }
    }

    /**
     * The worktree's uncommitted changes, one {@code git status --porcelain}
     * line each (for example {@code " M src/App.java"}, {@code "?? notes.txt"}),
     * in git's own order. This is exactly the probe {@link #remove} and
     * {@link #isWorktreeClean} answer, so what the caller shows the user before
     * a confirmed forced delete is what git would refuse over -- including the
     * {@code --ignore-submodules=dirty} line: dirty submodule <em>content</em>
     * never blocks a remove, so it must not appear as work the delete would
     * discard, while a changed submodule <em>commit</em> still does.
     *
     * <p>The future completes exceptionally (a {@link GitCommandFailedException}
     * wrapped per {@link CompletableFuture} convention) on any failure: a
     * caller that cannot list the changes must not render an empty list as
     * "these changes will be discarded". An empty list means the worktree is
     * clean.</p>
     */
    public CompletableFuture<List<String>> uncommittedChanges(Path worktree) {
        return CompletableFuture.supplyAsync(() -> uncommittedChangesBlocking(worktree), executor);
    }

    /**
     * Best-effort answer to when a worktree last gained meaningful content:
     * the newest of its HEAD commit, root-directory timestamp, and every
     * modified, deleted, or untracked path. This deliberately does not use
     * the index timestamp: a read-only {@code git status} may refresh the
     * index and would make an untouched tree look newly active.
     *
     * <p>The query is bounded and runs on this service's executor. Callers
     * should treat a failed future as "age unknown", never as stale.</p>
     */
    public CompletableFuture<Instant> lastActivity(Path worktree) {
        return CompletableFuture.supplyAsync(() -> lastActivityBlocking(worktree), executor);
    }

    /**
     * Where a directory sits in git: the main checkout of its repository and
     * the branch checked out in its worktree, empty when HEAD is detached.
     */
    public record Checkout(Path mainCheckout, Optional<String> branch) {
        public Checkout {
            Objects.requireNonNull(mainCheckout, "mainCheckout");
            Objects.requireNonNull(branch, "branch");
        }
    }

    /**
     * {@code directory}'s main checkout and branch from one bounded
     * {@code git rev-parse}, on this service's executor. It works for a
     * linked worktree and for any directory inside one. A repository whose
     * common git directory is not named {@code .git} (bare, or a separate
     * git dir) has no main checkout to name, and fails the future.
     */
    public CompletableFuture<Checkout> checkoutOf(Path directory) {
        return CompletableFuture.supplyAsync(() -> checkoutOfBlocking(directory), executor);
    }

    /** Synchronous form of {@link #checkoutOf}, package-private for tests. */
    Checkout checkoutOfBlocking(Path directory) {
        Path git = locator.locate()
                .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));
        List<String> command = List.of(
                git.toString(), "-C", directory.toAbsolutePath().normalize().toString(),
                "rev-parse", "--path-format=absolute", "--git-common-dir", "--abbrev-ref", "HEAD");
        ProcessResult result = run(command);
        if (result.exitCode() != 0) {
            throw new GitCommandFailedException(command, result.exitCode(), ProcessRunner.excerpt(result.stderr()));
        }
        return parseCheckout(command, result.stdout());
    }

    /** Pure: rev-parse prints the common git directory, then the branch or {@code HEAD} when detached. */
    static Checkout parseCheckout(List<String> command, String stdout) {
        String[] lines = stdout.strip().split("\\R");
        if (lines.length != 2) {
            throw new GitCommandFailedException(command, 0, "unexpected rev-parse output");
        }
        Path common = Path.of(lines[0].strip());
        Path main = common.getParent();
        if (main == null || !".git".equals(String.valueOf(common.getFileName()))) {
            throw new GitCommandFailedException(command, 0, "no main checkout for git directory " + common);
        }
        String head = lines[1].strip();
        return new Checkout(main, head.equals("HEAD") ? Optional.empty() : Optional.of(head));
    }

    /** Synchronous form of {@link #lastActivity}, package-private for tests. */
    Instant lastActivityBlocking(Path worktree) {
        Path git = locator.locate()
                .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));
        Path root = worktree.toAbsolutePath().normalize();
        Instant latest = modifiedAt(root);

        List<String> logCommand = List.of(
                git.toString(), "-C", root.toString(),
                "log", "-1", "--format=%ct", "HEAD");
        ProcessResult log = run(logCommand);
        if (log.exitCode() != 0) {
            throw new GitCommandFailedException(logCommand, log.exitCode(), ProcessRunner.excerpt(log.stderr()));
        }
        try {
            latest = later(latest, Instant.ofEpochSecond(Long.parseLong(log.stdout().strip())));
        } catch (NumberFormatException e) {
            throw new GitCommandFailedException(logCommand, log.exitCode(), "invalid commit timestamp");
        }

        List<String> changedCommand = List.of(
                git.toString(), "-C", root.toString(),
                "ls-files", "-m", "-o", "-d", "--exclude-standard", "-z");
        ProcessResult changed = run(changedCommand);
        if (changed.exitCode() != 0) {
            throw new GitCommandFailedException(changedCommand, changed.exitCode(),
                    ProcessRunner.excerpt(changed.stderr()));
        }
        for (String relative : changed.stdout().split("\u0000", -1)) {
            if (relative.isEmpty()) {
                continue;
            }
            Path candidate = root.resolve(relative).normalize();
            if (!candidate.startsWith(root)) {
                continue;
            }
            // A deleted path has no timestamp. Its closest surviving parent
            // records the removal and is the conservative activity signal.
            while (!Files.exists(candidate) && !candidate.equals(root)) {
                candidate = candidate.getParent();
            }
            latest = later(latest, modifiedAt(candidate));
        }
        return latest;
    }

    private static Instant modifiedAt(Path path) {
        try {
            return Files.getLastModifiedTime(path).toInstant();
        } catch (IOException e) {
            throw new GitCommandFailedException(List.of("stat", path.toString()), -1,
                    e.getMessage() == null ? "could not read modification time" : e.getMessage());
        }
    }

    private static Instant later(Instant left, Instant right) {
        return left.isAfter(right) ? left : right;
    }

    /** Synchronous form of {@link #uncommittedChanges}, package-private for tests. */
    List<String> uncommittedChangesBlocking(Path worktree) {
        Path git = locator.locate()
                .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));
        List<String> command = statusCommand(git, worktree);
        ProcessResult result = run(command);
        if (result.exitCode() != 0) {
            throw new GitCommandFailedException(command, result.exitCode(), ProcessRunner.excerpt(result.stderr()));
        }
        // Lines are split first and only the trailing newline is stripped:
        // a whole-output strip() would eat the FIRST line's leading status
        // column (" M README.md" -- an unstaged modification -- degrading to
        // "M README.md", which parses as staged) while every other line kept
        // its column.
        if (result.stdout().isBlank()) {
            return List.of();
        }
        return result.stdout().stripTrailing().lines()
                .map(line -> line.endsWith("\r") ? line.substring(0, line.length() - 1) : line)
                .toList();
    }

    /** Synchronous form of {@link #remove}/{@link #removeForced}, package-private for tests. */
    void removeBlocking(Path repositoryRoot, Path worktreePath, Optional<String> branch, boolean force) {
        removeBlocking(repositoryRoot, worktreePath, branch, force ? ForceMode.ALL : ForceMode.NONE);
    }

    private enum ForceMode { NONE, DIRTY, ALL }

    private void removeBlocking(Path repositoryRoot, Path worktreePath, Optional<String> branch, ForceMode force) {
        Path git = locator.locate()
                .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));

        // Guard OFF the main checkout: deleting it would destroy the
        // repository. Resolved against the live worktree list rather than
        // trusting the caller's idea of which entry is main -- and the same
        // pass captures the target's own entry, whose lock state decides
        // below whether a refusal is a force-able lock or real dirt.
        Path normalizedTarget = worktreePath.toAbsolutePath().normalize();
        Optional<Worktree> targetEntry = Optional.empty();
        for (Worktree worktree : listBlocking(repositoryRoot)) {
            if (samePath(worktree.path(), normalizedTarget)) {
                if (worktree.mainCheckout()) {
                    throw new IllegalArgumentException(
                            "Refusing to remove the main checkout at " + normalizedTarget);
                }
                targetEntry = Optional.of(worktree);
            }
        }

        if (targetEntry.isEmpty()) {
            // The worktree is already gone from `git worktree list` -- it
            // was removed outside the app (rm -rf plus `git worktree prune`,
            // or a prior `git worktree remove`). `git worktree remove` would
            // fail with "is not a working tree", which is not a failure the
            // user can act on: the state they asked for (worktree gone) is
            // already the state on disk. Treat it as success and fall through
            // to the branch-delete step so the caller can refresh the UI to
            // mirror reality instead of stranding a row that no longer exists.
            // A failed removal can leave the registry clean while a
            // half-deleted directory survives on disk. Two shapes exist,
            // depending on where git's deletion traversal died (per
            // filesystem readdir order, same git version): the .git pointer
            // file survives with its gitdir target gone
            // (isWorktreeLeftover), or git already unlinked the .git file
            // and everything else it could reach, leaving a directory with
            // no .git marker at all (observed on the CI runner: contents=[config]).
            // Both are cleaned: the caller asked to remove a worktree at this
            // exact path and the registry no longer claims it, a directory
            // git still owns always carries a .git marker (file for a
            // worktree, directory for a standalone repo), and the retry path
            // (removeWithRecovery) already deletes such leftovers
            // unconditionally -- refusing the gitless shape here alone would
            // strand the debris, since nothing else ever cleans it. The
            // residual risk -- an outside-removed worktree whose directory
            // the user repurposed with gitless, versionless content before
            // clicking remove on the stale row -- is accepted; anything with
            // a .git marker keeps hands off.
            if (Files.exists(normalizedTarget)
                    && (isWorktreeLeftover(normalizedTarget) || isGitless(normalizedTarget))) {
                deleteLeftoverTree(normalizedTarget);
            }
            run(List.of(git.toString(), "-C", repositoryRoot.toString(), "worktree", "prune"));
        } else if (force == ForceMode.ALL) {
            // User-confirmed destructive delete: double-force overrides both
            // uncommitted work and a lock -- a single --force discards the
            // former but git still refuses a locked worktree without the second.
            forceRemove(git, repositoryRoot, normalizedTarget);
        } else if (force == ForceMode.DIRTY) {
            if (targetEntry.get().locked()) {
                throw new WorktreeLockedException(normalizedTarget, targetEntry.get().lockReason());
            }
            forceRemoveDirty(git, repositoryRoot, normalizedTarget);
        } else {
            List<String> removeCommand = List.of(
                    git.toString(), "-C", repositoryRoot.toString(),
                    "worktree", "remove", normalizedTarget.toString());
            ProcessResult removed = run(removeCommand);
            if (removed.exitCode() != 0) {
                if (targetEntry.map(Worktree::locked).orElse(false)) {
                    // A lock is a deliberate "do not remove" marker, not lost
                    // work, and no plain --force overrides it: surface it (with
                    // git's reason) so the UI can ask before double-forcing.
                    throw new WorktreeLockedException(normalizedTarget, targetEntry.flatMap(Worktree::lockReason));
                } else if (!registeredWorktree(git, repositoryRoot, normalizedTarget)) {
                    // git's mid-deletion failure deregisters the worktree
                    // while the half-deleted directory survives on disk; the
                    // dirt isClean() would now see is git's own deletion
                    // debris, not user work, so recover before classifying.
                    ProcessResult recovered = removeWithRecovery(git, repositoryRoot, normalizedTarget, removeCommand);
                    if (recovered.exitCode() != 0) {
                        throw new GitCommandFailedException(removeCommand, removed.exitCode(), ProcessRunner.excerpt(removed.stderr()));
                    }
                } else if (mayRetryWithForce(git, normalizedTarget)) {
                    forceRemove(git, repositoryRoot, normalizedTarget);
                } else if (Files.exists(normalizedTarget) && !isClean(git, normalizedTarget)) {
                    // The refusal protects real uncommitted work: report it as
                    // such so the UI can offer a confirmed forced delete.
                    throw new WorktreeNotCleanException(normalizedTarget);
                } else {
                    // Not a lock, not dirt, not a missing tree: the most
                    // likely leftover refusal is a deletion failure, so let
                    // the recovery pass have a go before reporting defeat.
                    ProcessResult recovered = removeWithRecovery(git, repositoryRoot, normalizedTarget, removeCommand);
                    if (recovered.exitCode() != 0) {
                        throw new GitCommandFailedException(removeCommand, removed.exitCode(), ProcessRunner.excerpt(removed.stderr()));
                    }
                }
            }
        }

        if (branch.isPresent() && !branch.get().isBlank()) {
            // --end-of-options: a branch name that looks like an option must
            // reach git as a branch name, never be parsed as a flag.
            List<String> branchCommand = List.of(
                    git.toString(), "-C", repositoryRoot.toString(),
                    "branch", "-D", "--end-of-options", branch.get());
            ProcessResult deleted;
            try {
                deleted = run(branchCommand);
            } catch (GitException e) {
                // The worktree half above already succeeded, so a timeout, a
                // spawn failure, or an interrupt here must still surface as
                // BranchNotDeletedException, never as the bare
                // GitCommandFailedException/GitCommandInterruptedException
                // run() throws for those. WorktreeSessionCleanup.classify
                // trusts that only BranchNotDeletedException means "worktree
                // gone, branch failed"; anything else reports the worktree
                // itself as kept, which would be false here -- it is already
                // gone. This wraps and rethrows without touching the
                // interrupt flag run() already set for the interrupt case.
                throw new BranchNotDeletedException(branch.get(), e);
            }
            if (deleted.exitCode() != 0) {
                throw new BranchNotDeletedException(branch.get(), deleted.exitCode(),
                        ProcessRunner.excerpt(deleted.stderr()));
            }
        }
    }

    /**
     * Captures the main checkout's merge-relevant state on this service's
     * background executor. Never throws for "not on a branch" or "branch
     * missing" -- those are reported in the result, because the caller has
     * distinct user-facing copy for each.
     */
    public CompletableFuture<MergeTarget> inspectMergeTarget(Path mainCheckout, String branch) {
        return CompletableFuture.supplyAsync(() -> inspectMergeTargetBlocking(mainCheckout, branch), executor);
    }

    /** Synchronous form of {@link #inspectMergeTarget}, package-private for tests. */
    MergeTarget inspectMergeTargetBlocking(Path mainCheckout, String branch) {
        Path git = locator.locate()
                .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));
        return inspectMergeTarget(git, mainCheckout, branch);
    }

    private static MergeTarget inspectMergeTarget(Path git, Path mainCheckout, String branch) {
        BaseState base = baseStateOf(git, mainCheckout);
        // refs/heads/ so a tag or a file of the same name can never answer
        // for the branch, and so the argument cannot start with '-'.
        Optional<String> tip = firstLine(run(List.of(
                git.toString(), "-C", mainCheckout.toString(),
                "rev-parse", "--verify", "--quiet", "--end-of-options", "refs/heads/" + branch)));
        return new MergeTarget(base.branch(), base.headOid(), tip, base.inProgress());
    }

    /**
     * Which sequencer operation the main checkout is in the middle of.
     * Rebase is checked first: a conflicted rebase records {@code
     * REBASE_HEAD} plus a {@code rebase-merge}/{@code rebase-apply}
     * directory rather than {@code MERGE_HEAD}, and the directory is the
     * signal that survives every git version we support.
     */
    private static MergeTarget.InProgress inProgressIn(Path git, Path mainCheckout) {
        Path gitDir = absoluteGitDir(git, mainCheckout);
        if (Files.isDirectory(gitDir.resolve("rebase-merge")) || Files.isDirectory(gitDir.resolve("rebase-apply"))) {
            return MergeTarget.InProgress.REBASE;
        }
        if (Files.exists(gitDir.resolve("MERGE_HEAD"))) {
            return MergeTarget.InProgress.MERGE;
        }
        if (Files.exists(gitDir.resolve("CHERRY_PICK_HEAD"))) {
            return MergeTarget.InProgress.CHERRY_PICK;
        }
        if (Files.exists(gitDir.resolve("REVERT_HEAD"))) {
            return MergeTarget.InProgress.REVERT;
        }
        if (Files.exists(gitDir.resolve("BISECT_LOG"))) {
            return MergeTarget.InProgress.BISECT;
        }
        return MergeTarget.InProgress.NONE;
    }

    private static Path absoluteGitDir(Path git, Path checkout) {
        List<String> command = List.of(
                git.toString(), "-C", checkout.toString(), "rev-parse", "--absolute-git-dir");
        ProcessResult result = run(command);
        if (result.exitCode() != 0) {
            throw new GitCommandFailedException(command, result.exitCode(), ProcessRunner.excerpt(result.stderr()));
        }
        return Path.of(result.stdout().strip());
    }

    /** The command's first output line, or empty when it failed or printed nothing. */
    private static Optional<String> firstLine(ProcessResult result) {
        if (result.exitCode() != 0) {
            return Optional.empty();
        }
        String value = result.stdout().strip();
        return value.isEmpty() ? Optional.empty() : Optional.of(value.lines().findFirst().orElse(value));
    }

    /**
     * Whether the worktree at {@code worktree} holds uncommitted work,
     * asked with the same predicate {@link #remove} uses -- see {@link
     * #isClean(Path, Path)} for why {@code --ignore-submodules=dirty}
     * matters here: gating the merge on {@code GitStatus.dirty()} instead
     * would leave the action permanently disabled in any repository with a
     * build-patched submodule, Drydock's own included.
     *
     * <p>Unlike the internal {@link #isClean(Path, Path)} that {@link
     * #remove} uses -- where a failed probe legitimately means "do not claim
     * this is clean" -- a non-zero {@code git status} here completes the
     * future exceptionally with {@link GitCommandFailedException}. Answering
     * {@code false} for a git failure (a worktree directory removed outside
     * the app, a corrupt index) would grey out Merge with "Commit or discard
     * the worktree's changes first" about changes that do not exist, and
     * would defeat the caller's deliberate {@code exceptionally(ex -> true)},
     * whose entire purpose is not to blame the user's changes for a git
     * failure that had nothing to do with them.</p>
     */
    public CompletableFuture<Boolean> isWorktreeClean(Path worktree) {
        return CompletableFuture.supplyAsync(() -> {
            Path git = locator.locate()
                    .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));
            List<String> command = statusCommand(git, worktree);
            ProcessResult result = run(command);
            if (result.exitCode() != 0) {
                throw new GitCommandFailedException(command, result.exitCode(),
                        ProcessRunner.excerpt(result.stderr()));
            }
            return result.stdout().isBlank();
        }, executor);
    }

    /**
     * What a merge attempt actually did, established by inspecting the
     * repository rather than by trusting an exit code or parsing stderr.
     *
     * <p>Ancestry ({@code merge-base --is-ancestor}) is deliberately NOT
     * the success oracle: a bare {@code checkout <branch>} or a {@code
     * reset --hard} in the main checkout makes it true, and both are
     * reachable by the agent that resolves conflicts -- after which the
     * caller would delete the branch that holds the only copy of the work.
     * {@link Merged} requires a commit on the expected base branch whose
     * parents are the recorded pre-merge HEAD and the recorded branch
     * tip.</p>
     */
    public sealed interface MergeVerdict {

        /** A real merge commit of the recorded tip now sits on the base branch. */
        record Merged(String mergeCommitOid) implements MergeVerdict { }

        /** The branch was already merged before the attempt; nothing to do but clean up. */
        record AlreadyMerged() implements MergeVerdict { }

        /** The merge stopped with unmerged index entries; {@code unmergedPaths} is never empty. */
        record Conflicted(List<String> unmergedPaths) implements MergeVerdict { }

        /** Nothing in progress and the branch is not merged -- from a poll, an aborted merge. */
        record NotMerged() implements MergeVerdict { }

        /** Git declined: a hook veto, a dirty base checkout, an unknown revision. */
        record Refused(String detail) implements MergeVerdict { }

        /** A repository state we did not predict; never treated as success. */
        record Indeterminate(String detail) implements MergeVerdict { }
    }

    /**
     * Runs {@code git merge --no-ff <branch>} in the main checkout and then
     * {@linkplain #verifyMerge verifies} the result. {@code target} must be
     * the {@link MergeTarget} captured immediately before this call: its
     * recorded HEAD and branch tip are what the verification is against.
     *
     * <p>The future completes exceptionally only for infrastructure
     * failures (no git executable, an unreadable repository). A merge that
     * did not happen is a {@link MergeVerdict}, not an exception, because
     * every outcome has its own user-facing copy and its own next step.</p>
     */
    public CompletableFuture<MergeVerdict> merge(Path mainCheckout, String branch, MergeTarget target) {
        return CompletableFuture.supplyAsync(() -> mergeBlocking(mainCheckout, branch, target), executor);
    }

    /**
     * Synchronous form of {@link #merge}, package-private so a test can
     * drive it on a thread of its own and interrupt that thread directly --
     * {@link CompletableFuture#cancel} does not interrupt a running task, so
     * exercising the interrupt path requires calling this directly.
     */
    MergeVerdict mergeBlocking(Path mainCheckout, String branch, MergeTarget target) {
        Path git = locator.locate()
                .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));
        // --end-of-options: a branch name that looks like an option must
        // reach git as a branch name, never be parsed as a flag.
        List<String> command = List.of(
                git.toString(), "-C", mainCheckout.toString(),
                "merge", "--no-ff", "--end-of-options", branch);
        ProcessResult result = null;
        Optional<String> spawnFailureDetail = Optional.empty();
        try {
            // Deliberately catches only GitCommandFailedException, not its
            // sibling GitCommandInterruptedException: a timeout or IO
            // failure still leaves a verdict to establish (git may have left
            // the repository mid-merge -- a real conflict, or even a
            // completed commit right before the timeout fired -- and
            // verify() below inspects that state directly instead of
            // trusting this outcome either way), but an interrupt means the
            // caller (future cancellation, executor shutdown) no longer
            // wants any more work done, including the read-only git queries
            // verify() would run. So an interrupt is left uncaught here and
            // propagates with the thread's interrupt status still set (see
            // run()) -- never silently swallowed, and never turned into a
            // verdict.
            result = run(command, MERGE_PROCESS_TIMEOUT);
        } catch (GitCommandFailedException e) {
            spawnFailureDetail = Optional.of(e.stderrExcerpt());
        }
        MergeVerdict verdict = verify(git, mainCheckout, target);
        if (verdict instanceof MergeVerdict.NotMerged) {
            if (spawnFailureDetail.isPresent()) {
                return new MergeVerdict.Refused(spawnFailureDetail.get());
            }
            return result.exitCode() == 0
                    ? new MergeVerdict.Indeterminate(
                            "git reported success but " + branch + " is not merged")
                    : new MergeVerdict.Refused(ProcessRunner.excerpt(result.stderr()));
        }
        return verdict;
    }

    /**
     * Re-verifies {@code target} without touching the repository -- the poll
     * used while an agent resolves conflicts in the main checkout.
     */
    public CompletableFuture<MergeVerdict> verifyMerge(Path mainCheckout, MergeTarget target) {
        return CompletableFuture.supplyAsync(() -> {
            Path git = locator.locate()
                    .orElseThrow(() -> new GitExecutableNotFoundException(locator.describeSearched()));
            return verify(git, mainCheckout, target);
        }, executor);
    }

    private static MergeVerdict verify(Path git, Path mainCheckout, MergeTarget target) {
        String tip = target.branchTipOid().orElseThrow(() -> new IllegalArgumentException(
                "inspectMergeTarget found no branch tip; the merge should never have been attempted"));
        if (target.baseBranch().isEmpty()) {
            // Not relied upon: a later task gates the merge action off a
            // detached main checkout before this is ever called. But this is
            // the boundary the destructive branch-delete step is gated on, so
            // it must not depend on a caller upstream getting that right --
            // MergeTarget's own javadoc calls a detached HEAD "a refusal, not
            // a label", and Optional.empty().equals(Optional.empty()) would
            // otherwise let the branch-equality check below wave it through.
            return new MergeVerdict.Indeterminate("the main checkout was on a detached HEAD, not a branch");
        }
        BaseState now = baseStateOf(git, mainCheckout);
        if (!now.branch().equals(target.baseBranch())) {
            return new MergeVerdict.Indeterminate("the main checkout is no longer on "
                    + target.baseBranch().orElse("the branch it was on"));
        }
        if (!now.headOid().equals(target.baseHeadOid())) {
            List<String> parents = parentsOf(git, mainCheckout, now.headOid());
            if (parents.contains(target.baseHeadOid()) && parents.contains(tip)) {
                return new MergeVerdict.Merged(now.headOid());
            }
            return new MergeVerdict.Indeterminate(target.baseBranch().orElse("the base branch")
                    + " moved to a commit that is not a merge of the branch");
        }
        List<String> diffCommand = List.of(
                git.toString(), "-C", mainCheckout.toString(),
                "diff", "--name-only", "--diff-filter=U");
        List<String> unmerged = linesOf(diffCommand, run(diffCommand));
        if (!unmerged.isEmpty()) {
            return new MergeVerdict.Conflicted(unmerged);
        }
        if (now.inProgress() == MergeTarget.InProgress.MERGE) {
            // (now.inProgress() comes from BaseState -- see baseStateOf below.)
            // MERGE_HEAD with no unmerged paths left: either a
            // pre-merge-commit hook vetoed the commit (git commit would not
            // re-run it), or an agent has staged every conflict's resolution
            // but not yet committed. A poll cannot tell which apart, and
            // "keep waiting" is the right next step either way.
            return new MergeVerdict.Refused("a merge is open in the main checkout but not committed");
        }
        if (isAncestor(git, mainCheckout, tip)) {
            return new MergeVerdict.AlreadyMerged();
        }
        return new MergeVerdict.NotMerged();
    }

    /** The base branch, its HEAD oid, and any sequencer operation in progress. */
    private record BaseState(Optional<String> branch, String headOid, MergeTarget.InProgress inProgress) { }

    /**
     * The main checkout's own state, without the branch-tip lookup: what
     * verification reads. Split out so {@code verify} never has to name a
     * branch it does not care about.
     */
    private static BaseState baseStateOf(Path git, Path mainCheckout) {
        // --quiet: a detached HEAD is an empty result, not an error.
        Optional<String> branch = firstLine(run(List.of(
                git.toString(), "-C", mainCheckout.toString(), "symbolic-ref", "--quiet", "--short", "HEAD")));
        List<String> headCommand = List.of(
                git.toString(), "-C", mainCheckout.toString(), "rev-parse", "HEAD");
        ProcessResult head = run(headCommand);
        if (head.exitCode() != 0) {
            throw new GitCommandFailedException(headCommand, head.exitCode(), ProcessRunner.excerpt(head.stderr()));
        }
        return new BaseState(branch, head.stdout().strip(), inProgressIn(git, mainCheckout));
    }

    /**
     * {@code merge-base --is-ancestor} uses exit 1 for a real "no" and any
     * other non-zero code for a failure (bad revision, corrupt repository) --
     * collapsing both to {@code false} would report {@link MergeVerdict#NotMerged()}
     * for an error the user never saw.
     */
    private static boolean isAncestor(Path git, Path mainCheckout, String oid) {
        List<String> command = List.of(git.toString(), "-C", mainCheckout.toString(),
                "merge-base", "--is-ancestor", "--end-of-options", oid, "HEAD");
        ProcessResult result = run(command);
        if (result.exitCode() == 0) {
            return true;
        }
        if (result.exitCode() == 1) {
            return false;
        }
        throw new GitCommandFailedException(command, result.exitCode(), ProcessRunner.excerpt(result.stderr()));
    }

    /** The parent oids of {@code oid}, from {@code rev-list --parents -n1}. */
    private static List<String> parentsOf(Path git, Path mainCheckout, String oid) {
        List<String> command = List.of(git.toString(), "-C", mainCheckout.toString(),
                "rev-list", "--parents", "-n", "1", "--end-of-options", oid);
        ProcessResult result = run(command);
        if (result.exitCode() != 0) {
            throw new GitCommandFailedException(command, result.exitCode(), ProcessRunner.excerpt(result.stderr()));
        }
        List<String> tokens = List.of(result.stdout().strip().split("\\s+"));
        return tokens.size() <= 1 ? List.of() : tokens.subList(1, tokens.size());
    }

    /**
     * A non-zero exit (locked or corrupt index, unreadable worktree) is never
     * silently equal to "no conflicted paths" -- verification would proceed
     * to {@code Refused}/{@code NotMerged} and the user would be told
     * something untrue about a real error.
     */
    private static List<String> linesOf(List<String> command, ProcessResult result) {
        if (result.exitCode() != 0) {
            throw new GitCommandFailedException(command, result.exitCode(), ProcessRunner.excerpt(result.stderr()));
        }
        if (result.stdout().isBlank()) {
            return List.of();
        }
        return result.stdout().strip().lines().toList();
    }

    /**
     * Removes {@code worktree} with a doubled {@code --force}. The second
     * {@code --force} is what lets git remove a <em>locked</em> worktree; a
     * single one clears only uncommitted work. Reached solely after the
     * caller has decided the removal is safe -- a user-confirmed override of
     * a lock or dirt, or one of {@link #mayRetryWithForce}'s no-work-to-lose
     * refusals (never a lock: those are diverted to confirmation upstream).
     */
    private static void forceRemove(Path git, Path repositoryRoot, Path worktree) {
        List<String> command = List.of(
                git.toString(), "-C", repositoryRoot.toString(),
                "worktree", "remove", "--force", "--force", worktree.toString());
        ProcessResult forced = removeWithRecovery(git, repositoryRoot, worktree, command);
        if (forced.exitCode() != 0) {
            throw new GitCommandFailedException(command, forced.exitCode(), ProcessRunner.excerpt(forced.stderr()));
        }
    }

    /** One force discards dirt but intentionally cannot override a lock. */
    private static void forceRemoveDirty(Path git, Path repositoryRoot, Path worktree) {
        List<String> command = List.of(
                git.toString(), "-C", repositoryRoot.toString(),
                "worktree", "remove", "--force", worktree.toString());
        ProcessResult result = removeWithRecovery(git, repositoryRoot, worktree, command);
        if (result.exitCode() != 0) {
            throw new GitCommandFailedException(command, result.exitCode(), ProcessRunner.excerpt(result.stderr()));
        }
    }

    /**
     * Runs one {@code git worktree remove} invocation, recovering the two
     * ways a removal can fail against a tree holding owner-unwritable
     * directories.
     *
     * <p>git deletes a worktree's files itself, and unlinking a directory
     * entry needs write permission on the directory holding it -- never on
     * the entry itself. Drydock publishes read-only trees (workflow staging,
     * see {@code app.drydock.sdlc.WorkflowStagingLayout}) under the plugin's
     * base directory, which a sandbox IDE puts inside the worktree it was
     * launched from, so a removal can die with "Permission denied" although
     * the user asked for exactly this destruction. Recovery never keys off
     * the failure text (git's wording is localized): first ask git whether
     * the worktree is still registered, because a failed attempt can leave
     * the worktree deregistered with a half-deleted directory on disk (git
     * unlinks what it can, deregisters, then dies on the unwritable
     * directory) -- that leftover is deleted and the registry pruned.
     * Otherwise the owner-write suppression on the worktree's directories
     * is cleared and the same command is re-run once.</p>
     */
    private static ProcessResult removeWithRecovery(Path git, Path repositoryRoot, Path worktree, List<String> command) {
        ProcessResult result = run(command);
        for (int attempt = 0; result.exitCode() != 0 && attempt < 2; attempt++) {
            if (!registeredWorktree(git, repositoryRoot, worktree)) {
                deleteLeftoverTree(worktree);
                ProcessResult pruned = run(List.of(
                        git.toString(), "-C", repositoryRoot.toString(), "worktree", "prune"));
                if (pruned.exitCode() != 0) {
                    LOG.log(Level.WARNING, "git worktree prune failed after removing the leftover of "
                            + worktree + ": " + ProcessRunner.excerpt(pruned.stderr()));
                }
                // The registry is clean and the directory is gone: the state
                // the caller asked for is reached, whatever exit code git
                // died with.
                return new ProcessResult(0, result.stdout(), result.stderr());
            }
            if (clearOwnerWriteProtection(worktree) == 0) {
                break;
            }
            result = run(command);
        }
        return result;
    }

    /** Whether {@code git worktree list} still carries an entry for {@code worktree}. */
    private static boolean registeredWorktree(Path git, Path repositoryRoot, Path worktree) {
        ProcessResult list = run(List.of(
                git.toString(), "-C", repositoryRoot.toString(), "worktree", "list", "--porcelain"));
        if (list.exitCode() != 0) {
            // Conservative: an unanswerable registry is treated as one that
            // still owns the tree, so no leftover is deleted behind git's
            // back.
            return true;
        }
        return list.stdout().lines()
                .filter(line -> line.startsWith("worktree "))
                .anyMatch(line -> samePath(Path.of(line.substring("worktree ".length())), worktree));
    }

    /**
     * Whether a directory no longer in {@code git worktree list} is the
     * leftover of a failed removal rather than something worth keeping. A
     * registered worktree always carries a {@code .git} file whose gitdir
     * pointer resolves into the repository's {@code .git/worktrees/<name>};
     * git deregisters a worktree by deleting that directory, so a surviving
     * {@code .git} file pointing at a gitdir that no longer exists is the
     * fingerprint of a removal that died mid-deletion. A directory with no
     * {@code .git} marker at all is the same removal, one unlink further
     * along (git's traversal order is readdir order, so where it dies -- and
     * whether the pointer file survives -- depends on the filesystem); the
     * caller decides whether that shape is safe to clean here. Anything with
     * an unresolvable or foreign pointer keeps hands off: a stale sidebar
     * row must never delete a directory the user has repurposed.
     */
    private static boolean isWorktreeLeftover(Path dir) {
        Path gitFile = dir.resolve(".git");
        if (!Files.isRegularFile(gitFile)) {
            return false;
        }
        try {
            String pointer = Files.readAllLines(gitFile).stream().findFirst().orElse("");
            if (!pointer.startsWith("gitdir:")) {
                return false;
            }
            Path target = dir.getFileSystem()
                    .getPath(pointer.substring("gitdir:".length()).strip());
            if (!target.isAbsolute()) {
                target = dir.resolve(target).normalize();
            }
            return !Files.exists(target);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Whether {@code dir} carries no {@code .git} marker at all: not the
     * pointer file of a worktree, not the directory of a standalone repo.
     * At a removal target the registry no longer claims, that is deletion
     * debris from a removal that died after unlinking the pointer file --
     * never a directory git still identifies as its own.
     */
    private static boolean isGitless(Path dir) {
        return !Files.exists(dir.resolve(".git"));
    }

    /**
     * Deletes a deregistered worktree's leftover directory without
     * following symlinks, restoring owner-write on the directories that
     * would otherwise block the deletions (files' own permissions never
     * block unlinking; only their directory's does). Never throws: a
     * leftover that survives is logged, not escalated, because the registry
     * is already clean and the branch-delete step must still run.
     */
    private static void deleteLeftoverTree(Path root) {
        try {
            deleteLeftover(root);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "could not delete the leftover worktree directory " + root, e);
        }
    }

    private static void deleteLeftover(Path dir) throws IOException {
        OwnerOnlyFiles.apply(dir, OwnerOnlyFiles.DIRECTORY);
        List<Path> children;
        try (Stream<Path> listed = Files.list(dir)) {
            children = listed.toList();
        }
        for (Path child : children) {
            if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                deleteLeftover(child);
            } else {
                Files.deleteIfExists(child);
            }
        }
        Files.deleteIfExists(dir);
    }

    /**
     * Restores owner-write on every directory under {@code root} that lacks
     * it, parent-first so an unenterable directory is fixed before its
     * children are enumerated. Returns the number of directories changed;
     * zero on a filesystem without POSIX permissions (there the OS ACLs
     * govern deletion and git's own failure stands).
     */
    private static int clearOwnerWriteProtection(Path dir) {
        if (!OwnerOnlyFiles.posix(dir)) {
            return 0;
        }
        int fixed = 0;
        try {
            if (!Files.getPosixFilePermissions(dir).contains(PosixFilePermission.OWNER_WRITE)) {
                OwnerOnlyFiles.apply(dir, OwnerOnlyFiles.DIRECTORY);
                fixed++;
            }
        } catch (IOException e) {
            return fixed;
        }
        List<Path> children;
        try (Stream<Path> listed = Files.list(dir)) {
            children = listed.toList();
        } catch (IOException e) {
            return fixed;
        }
        for (Path child : children) {
            if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                fixed += clearOwnerWriteProtection(child);
            }
        }
        return fixed;
    }

    /**
     * Whether a refused plain {@code git worktree remove} may be retried
     * with {@code --force}. Only two refusals qualify, and neither can cost
     * the user work:
     *
     * <ul>
     *   <li>The worktree's files are already gone (rm -rf'd outside the
     *       app): git refuses with "validation failed, cannot remove
     *       working tree: '&lt;path&gt;/.git' does not exist" and there is no
     *       working copy left to lose.</li>
     *   <li>The worktree has submodules checked out into it. Git's
     *       {@code validate_no_submodules} guard runs only on the non-force
     *       path and refuses <em>unconditionally</em> -- "working trees
     *       containing submodules cannot be moved or removed" -- however
     *       clean the worktree is, so a repository with a vendored
     *       submodule (Drydock's own {@code third_party/ghostty}) could
     *       otherwise never be deleted from the sidebar. We re-run the
     *       cleanliness check git skipped and force only when it passes.</li>
     * </ul>
     */
    private static boolean mayRetryWithForce(Path git, Path worktree) {
        if (!Files.exists(worktree.resolve(".git"))) {
            return true;
        }
        return hasSubmodulesCheckedOut(git, worktree) && isClean(git, worktree);
    }

    /**
     * Mirrors git's own condition: a submodule counts as present only once
     * its git dir has been created under the worktree's
     * {@code modules/} directory ({@code git submodule update --init}),
     * which is why an uninitialized submodule does not block a plain
     * remove. Detected from the directory rather than git's message, whose
     * wording is localized.
     */
    private static boolean hasSubmodulesCheckedOut(Path git, Path worktree) {
        List<String> command = List.of(git.toString(), "-C", worktree.toString(), "rev-parse", "--absolute-git-dir");
        ProcessResult result = run(command);
        if (result.exitCode() != 0) {
            return false;
        }
        return Files.isDirectory(Path.of(result.stdout().strip()).resolve("modules"));
    }

    /**
     * Whether {@code worktree} holds uncommitted work of its own.
     *
     * <p>{@code --ignore-submodules=dirty} draws the line exactly where it
     * belongs: modified <em>content</em> inside a vendored submodule is
     * ignored, because the build leaves it that way on every run (Drydock
     * patches ghostty via {@code scripts/build-ghostty.sh}) and blocking on
     * it would make such a worktree undeletable -- but a changed submodule
     * <em>commit</em> is still reported, because bumping the vendored
     * revision is real uncommitted work in this worktree's index. Plain
     * {@code =all} would hide that bump and force it away.</p>
     */
    private static boolean isClean(Path git, Path worktree) {
        ProcessResult result = run(statusCommand(git, worktree));
        return result.exitCode() == 0 && result.stdout().isBlank();
    }

    /** The one cleanliness probe, shared so the public and internal forms can never diverge. */
    private static List<String> statusCommand(Path git, Path worktree) {
        return List.of(
                git.toString(), "-C", worktree.toString(),
                "status", "--porcelain", "--ignore-submodules=dirty");
    }

    private static boolean samePath(Path a, Path b) {
        // Files.isSameFile returns false (rather than throwing) when neither
        // path exists, so a prunable worktree whose directory was removed
        // outside git would never reach a fallback. Compare canonical forms:
        // toRealPath resolves symlinks where the path exists, and the
        // existing-prefix walk in canonical(Path) handles where it does not,
        // so macOS's /var -> /private/var temp-directory symlink still matches
        // the /private/var/... form git records in `worktree list --porcelain`.
        return canonical(a).equals(canonical(b));
    }

    /**
     * The real (symlink-resolved) form of {@code p}, the canonical key a
     * removed worktree is reported under and a per-worktree owner (e.g.
     * the language-server registry) keys its worktrees by:
     * macOS's temp directory lives under {@code /var}, a symlink to
     * {@code /private/var}, while git records the resolved
     * {@code /private/var/...} form, so raw absolute paths would not match.
     * When the path exists, {@link Path#toRealPath} resolves symlinks
     * directly; when it does not (a {@code prunable} worktree whose
     * directory was removed outside git), {@code toRealPath} throws and the
     * longest existing prefix is resolved instead, appending the rest
     * verbatim. This matters on macOS for the same reason in both users:
     * without it, a prunable worktree would not match its list entry, be
     * mistaken for one that was already removed, and have its prune
     * skipped, leaving the branch undeletable.
     */
    public static Path canonical(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            Path absolute = p.toAbsolutePath().normalize();
            Path resolved = absolute.getRoot();
            int count = absolute.getNameCount();
            int i = 0;
            for (; i < count; i++) {
                try {
                    resolved = resolved.resolve(absolute.getName(i)).toRealPath();
                } catch (IOException nested) {
                    break;
                }
            }
            for (; i < count; i++) {
                resolved = resolved.resolve(absolute.getName(i));
            }
            return resolved.normalize();
        }
    }

    @Override
    public void close() {
        if (ownsExecutor) {
            executor.shutdown();
        }
    }

    // ---- parsing: git worktree list --porcelain ----

    /**
     * Whether the worktree path belongs to JetBrains Air's temporary worktree
     * convention (e.g. {@code ~/.air/worktrees/} or containing {@code .air/worktrees}),
     * which Drydock's worktree scans intentionally ignore to prevent tool collisions.
     */
    static boolean isAirWorktree(Path path) {
        if (path == null) {
            return false;
        }
        String abs = path.toAbsolutePath().normalize().toString();
        String lower = abs.toLowerCase(Locale.ROOT);
        String home = System.getProperty("user.home", "");
        String airHome = home.isEmpty() ? "" : Path.of(home).resolve(".air").toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        return lower.contains(".air/worktrees") || lower.contains("/.air/") || lower.contains("\\.air\\")
                || (!airHome.isEmpty() && lower.startsWith(airHome));
    }

    /**
     * Parses the porcelain worktree listing: stanzas separated by blank
     * lines, each starting with {@code worktree <path>} followed by
     * attribute lines ({@code HEAD <oid>}, {@code branch refs/heads/<name>},
     * {@code detached}, {@code bare}, {@code locked ...}, ...). The first
     * stanza is the main checkout.
     */
    static List<Worktree> parse(String stdout) {
        List<Worktree> worktrees = new ArrayList<>();
        Path path = null;
        Optional<String> branch = Optional.empty();
        boolean detached = false;
        boolean bare = false;
        boolean prunable = false;
        boolean locked = false;
        Optional<String> lockReason = Optional.empty();

        for (String rawLine : stdout.split("\n", -1)) {
            String line = rawLine.strip();
            if (line.isEmpty()) {
                if (path != null && !bare && !isAirWorktree(path)) {
                    worktrees.add(new Worktree(path, branch, worktrees.isEmpty(), detached, prunable, locked, lockReason, false));
                }
                path = null;
                branch = Optional.empty();
                detached = false;
                bare = false;
                prunable = false;
                locked = false;
                lockReason = Optional.empty();
            } else if (line.startsWith("worktree ")) {
                path = Path.of(line.substring("worktree ".length())).normalize();
            } else if (line.startsWith("branch ")) {
                String ref = line.substring("branch ".length());
                String prefix = "refs/heads/";
                branch = Optional.of(ref.startsWith(prefix) ? ref.substring(prefix.length()) : ref);
            } else if (line.equals("detached")) {
                detached = true;
            } else if (line.equals("bare")) {
                bare = true;
            } else if (line.equals("prunable") || line.startsWith("prunable ")) {
                prunable = true;
            } else if (line.equals("locked") || line.startsWith("locked ")) {
                locked = true;
                String reason = line.equals("locked") ? "" : line.substring("locked ".length()).strip();
                lockReason = reason.isEmpty() ? Optional.empty() : Optional.of(reason);
            }
        }
        if (path != null && !bare && !isAirWorktree(path)) {
            worktrees.add(new Worktree(path, branch, worktrees.isEmpty(), detached, prunable, locked, lockReason, false));
        }
        return List.copyOf(worktrees);
    }

    // ---- process execution (shared ProcessRunner, git-flavored failure translation) ----

    private static ProcessResult run(List<String> command) {
        return run(command, PROCESS_TIMEOUT);
    }

    private static ProcessResult run(List<String> command, Duration timeout) {
        try {
            return ProcessRunner.run(command, null, timeout);
        } catch (IOException e) {
            throw new GitCommandFailedException(command, -1, e.getMessage() == null ? "" : e.getMessage());
        } catch (ProcessTimeoutException e) {
            throw new GitCommandFailedException(command, -1,
                    "timed out after " + timeout.toSeconds() + "s (killed)");
        } catch (InterruptedException e) {
            // Distinct type from the timeout/IO cases above: an interrupt
            // means the caller no longer wants any git command run at all
            // (see merge()'s catch block), where a timeout still permits one
            // more read-only inspection. The flag is restored, never
            // cleared, so it survives to whichever frame is prepared to act
            // on it.
            Thread.currentThread().interrupt();
            throw new GitCommandInterruptedException(command);
        }
    }
}
