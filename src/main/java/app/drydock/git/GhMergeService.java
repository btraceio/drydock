package app.drydock.git;

import app.drydock.app.LoginShellEnvironment;
import app.drydock.process.ProcessResult;
import app.drydock.process.ProcessRunner;
import app.drydock.process.ProcessTimeoutException;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Squash-merges a pull request and deletes its head branch:
 * {@code gh pr merge <number> --squash --delete-branch}. The plugin's one
 * direct merge write; the merge method is fixed (squash) and never
 * prompted for, because a non-interactive {@code gh pr merge} needs an
 * explicit method and the caller has already confirmed the merge in the
 * UI.
 *
 * <p>Shape of {@link GhCiRerunService}: a write on its own executor, gh
 * located once ({@link GhExecutableLocator} over the live login-shell
 * PATH), the child's PATH widened by {@link GhCliService#pathWithFallbacks}
 * so a gh shim can re-exec, stdin discarded so nothing can prompt, a 30 s
 * bound. gh runs in the repository checkout ({@code root}), resolving the
 * repository from its remote unless {@code repository} names OWNER/REPO or
 * HOST/OWNER/REPO.</p>
 *
 * <p>Outcomes keep what a merge really did, because gh's cleanup steps run
 * after the merge itself: gh's {@code --delete-branch} deletes the remote
 * branch and then the local one, and a local branch checked out in
 * another worktree -- which Drydock's session worktrees routinely are --
 * makes gh skip that local delete with a warning while the merge and the
 * remote delete stand. So exit 0 is {@link Merged}, a non-zero exit whose
 * stderr names a failed branch deletion is also {@link Merged} (the merge
 * happened; only the cleanup did not), and any other non-zero exit is
 * {@link Refused} -- gh failed before or during the merge. A killed or
 * unlaunched gh is {@link Unknown} and {@link Unavailable} respectively:
 * whether GitHub merged is not known.</p>
 */
public final class GhMergeService implements AutoCloseable {

    private static final Logger LOG = System.getLogger(GhMergeService.class.getName());

    /** A merge write's bound, as {@code GhCiRerunService}'s; must stay below any caller's own join timeout. */
    public static final Duration PROCESS_TIMEOUT = Duration.ofSeconds(30);

    /** gh's post-merge cleanup errors carry this prefix; the merge itself has already happened. */
    static final String BRANCH_DELETE_FAILURE = "failed to delete";

    /** What one merge request resolved to. */
    public sealed interface Outcome permits Merged, Refused, Unavailable, Unknown {
    }

    /** GitHub merged the pull request, whatever its branch cleanup then did. */
    public record Merged(String note) implements Outcome {
        public Merged {
            Objects.requireNonNull(note, "note");
        }

        /** A merge with no caveat: everything gh was asked for happened. */
        public static Merged clean() {
            return new Merged("");
        }
    }

    /** gh failed without merging: refused by GitHub, or the command was wrong. */
    public record Refused(String message) implements Outcome {
        public Refused {
            Objects.requireNonNull(message, "message");
        }
    }

    /** gh is missing or not authenticated; nothing was attempted. */
    public record Unavailable(String message) implements Outcome {
        public Unavailable {
            Objects.requireNonNull(message, "message");
        }
    }

    /**
     * The request timed out or was interrupted after gh started, or gh could
     * not be launched: whether GitHub merged is unknown.
     */
    public record Unknown(String message) implements Outcome {
        public Unknown {
            Objects.requireNonNull(message, "message");
        }
    }

    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private volatile Optional<Path> cachedExecutable;

    public GhMergeService() {
        this(Executors.newVirtualThreadPerTaskExecutor(), true);
    }

    /** For callers that supply their own executor (and own its shutdown). */
    public GhMergeService(ExecutorService executor) {
        this(executor, false);
    }

    private GhMergeService(ExecutorService executor, boolean ownsExecutor) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.ownsExecutor = ownsExecutor;
    }

    /**
     * Squash-merges PR {@code number} off the calling thread, with {@code
     * root} as gh's cwd and its head branch deleted after the merge. The
     * future never completes exceptionally.
     *
     * @throws IllegalArgumentException synchronously when {@code number} is not positive
     */
    public CompletableFuture<Outcome> mergePullRequest(Path root, Optional<String> repository, int number) {
        requirePositive(number);
        Objects.requireNonNull(repository, "repository");
        return CompletableFuture.supplyAsync(
                () -> mergeWith(locate(), root, repository, number, PROCESS_TIMEOUT), executor);
    }

    /** The merge with gh already looked up (empty: not installed); static so a scripted gh can drive it. */
    static Outcome mergeWith(Optional<Path> located, Path root, Optional<String> repository, int number,
                             Duration timeout) {
        requirePositive(number);
        Path gh = located.orElse(null);
        if (gh == null) {
            return new Unavailable("gh is not installed");
        }
        if (repository.filter(value -> !GhCliService.validRepository(value)).isPresent()) {
            return new Refused("The configured GitHub repository is not OWNER/REPO or HOST/OWNER/REPO");
        }
        ProcessResult result;
        try {
            result = ProcessRunner.run(command(gh, repository, number), options(root, timeout));
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not launch gh to merge pull request " + number + ": " + e.getMessage());
            return new Unknown("Could not run gh: " + e.getMessage());
        } catch (ProcessTimeoutException e) {
            LOG.log(Level.WARNING, "gh pr merge for pull request " + number + " timed out after "
                    + timeout.toSeconds() + "s and was killed");
            return new Unknown("Merging pull request " + number + " timed out after " + timeout.toSeconds()
                    + "s. Whether GitHub merged it is unknown -- check the pull request before asking again.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Unknown("Merging pull request " + number + " was interrupted. Whether GitHub merged"
                    + " it is unknown -- check the pull request before asking again.");
        }
        return outcomeOf(result, number);
    }

    /**
     * Exit 0 is a merge, whatever the stderr (gh's branch cleanup warns
     * there). A non-zero exit whose stderr names a failed branch deletion
     * is also a merge -- gh deletes the branches only after the merge
     * succeeded -- with the failure as the note. Any other non-zero exit
     * refused the merge; the stderr excerpt says why. Pure aside from the
     * log.
     */
    static Outcome outcomeOf(ProcessResult result, int number) {
        String excerpt = ProcessRunner.excerpt(result.stderr());
        if (result.exitCode() == 0) {
            return Merged.clean();
        }
        if (excerpt.contains(BRANCH_DELETE_FAILURE)) {
            LOG.log(Level.WARNING, "gh pr merge for pull request " + number + " merged but its branch cleanup"
                    + " failed: " + excerpt);
            return new Merged("The merge succeeded, but the head branch could not be deleted: " + excerpt);
        }
        LOG.log(Level.WARNING, "gh pr merge for pull request " + number + " exited " + result.exitCode()
                + (excerpt.isBlank() ? "" : ": " + excerpt));
        return new Refused(excerpt.isBlank() ? "gh pr merge exited " + result.exitCode() : excerpt);
    }

    /**
     * The argv: {@code gh pr merge <number> --squash --delete-branch
     * [--repo slug]}. gh has no {@code --end-of-options}: nothing
     * positional here can start with {@code -} (a validated repository, a
     * positive number). Pure.
     */
    static List<String> command(Path gh, Optional<String> repository, int number) {
        List<String> command = new ArrayList<>(List.of(gh.toString(), "pr", "merge", String.valueOf(number),
                "--squash", "--delete-branch"));
        repository.ifPresent(value -> command.addAll(List.of("--repo", value)));
        return List.copyOf(command);
    }

    private static ProcessRunner.Options options(Path workingDirectory, Duration timeout) {
        String rawPath = LoginShellEnvironment.currentRealPath();
        Map<String, String> environment = rawPath == null
                ? Map.of() : Map.of("PATH", GhCliService.pathWithFallbacks(rawPath));
        return new ProcessRunner.Options(workingDirectory, timeout, true, environment);
    }

    private static void requirePositive(int number) {
        if (number <= 0) {
            throw new IllegalArgumentException("number must be positive: " + number);
        }
    }

    private Optional<Path> locate() {
        Optional<Path> cached = cachedExecutable;
        if (cached != null) {
            return cached;
        }
        Optional<Path> found = GhExecutableLocator.locate(LoginShellEnvironment.currentRealPath());
        cachedExecutable = found;
        return found;
    }

    @Override
    public void close() {
        if (ownsExecutor) {
            executor.shutdown();
        }
    }
}
