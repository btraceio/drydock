package app.drydock.github;

import app.drydock.domain.PullRequestTarget;
import app.drydock.git.GhExecutableLocator;
import app.drydock.github.GitHubReviewRequest.Comment;
import app.drydock.github.GitHubReviewRequest.Event;
import app.drydock.process.ProcessResult;
import app.drydock.process.ProcessRunner;
import app.drydock.process.ProcessTimeoutException;
import app.drydock.state.json.JsonParseException;
import app.drydock.state.json.JsonParser;
import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonValue.JsonObject;
import app.drydock.state.json.JsonValue.JsonString;
import app.drydock.state.json.JsonWriter;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The only class that runs {@code gh} to post a PR review. Same
 * executor/{@code locate()}/{@code runIn} shape as {@link
 * app.drydock.git.GhCliService}, which is read-only. It and
 * {@link GitHubIssueMirrorService} (a task's mirror issue) are the only
 * places that mutate a repository on GitHub's side, so their failure modes
 * are kept as distinct from each other as {@code GhCliService}'s successes
 * are.
 */
public final class GitHubReviewService implements AutoCloseable {

    private static final Logger LOG = System.getLogger(GitHubReviewService.class.getName());

    /**
     * A write deserves at least as long as a read ({@code GhCliService}
     * reads at 15s); reviews can carry several comments, so this is longer.
     */
    private static final Duration PROCESS_TIMEOUT = Duration.ofSeconds(30);

    /** Bounds the {@code gh auth status} probe behind {@link #unavailableReason}. */
    private static final Duration AUTH_TIMEOUT = Duration.ofSeconds(15);

    /** What posting a review resolved to. Never a fourth, ambiguous outcome. */
    public sealed interface SubmitOutcome permits Posted, Rejected, Unavailable {
    }

    /** The review landed; {@code reviewUrl} is GitHub's own link to it when {@code gh} reported one. */
    public record Posted(String reviewUrl) implements SubmitOutcome {
    }

    /** {@code gh} ran and GitHub refused the request, or the outcome could not be confirmed. */
    public record Rejected(String message) implements SubmitOutcome {
    }

    /** {@code gh} is missing or not authenticated; nothing was attempted. */
    public record Unavailable(String message) implements SubmitOutcome {
    }

    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private volatile Optional<Path> cachedExecutable;

    public GitHubReviewService() {
        this(Executors.newVirtualThreadPerTaskExecutor(), true);
    }

    /** For tests/callers that want to supply their own executor (and own its shutdown). */
    public GitHubReviewService(ExecutorService executor) {
        this(executor, false);
    }

    private GitHubReviewService(ExecutorService executor, boolean ownsExecutor) {
        this.executor = executor;
        this.ownsExecutor = ownsExecutor;
    }

    /** Whether a {@code gh} executable is installed (cached after the first check). PATH only -- see {@link #unavailableReason}. */
    public boolean isAvailable() {
        return locate().isPresent();
    }

    /**
     * Posts one review -- summary and every comment together, so a rejected
     * request never lands half of it. Runs off the UI thread; {@code root}
     * is the working directory {@code gh} resolves {@code owner/repo} from.
     */
    public CompletableFuture<SubmitOutcome> submit(Path root, int pr, Event event, String summary,
                                                     List<Comment> comments) {
        return CompletableFuture.supplyAsync(() -> submitBlocking(root, pr, event, summary, comments), executor);
    }

    public CompletableFuture<SubmitOutcome> submit(Path root, PullRequestTarget target, Event event, String summary,
                                                     List<Comment> comments) {
        return CompletableFuture.supplyAsync(() -> submitBlocking(root, target.number(), Optional.of(target),
                event, summary, comments), executor);
    }

    SubmitOutcome submitBlocking(Path root, int pr, Event event, String summary, List<Comment> comments) {
        return submitBlocking(root, pr, Optional.empty(), event, summary, comments);
    }

    private SubmitOutcome submitBlocking(Path root, int pr, Optional<PullRequestTarget> target, Event event,
                                         String summary, List<Comment> comments) {
        Path gh = locate().orElse(null);
        if (gh == null) {
            return new Unavailable("gh is not installed");
        }
        String body = JsonWriter.write(GitHubReviewRequest.body(event, summary, comments));
        // Deletion is unconditional from the moment the file exists: createTempFile
        // and writeString both live inside this try, so a write failure (disk full,
        // permission change mid-write) still hits the finally below rather than
        // leaving review text -- someone's draft comments -- orphaned on disk.
        Path tempFile;
        try {
            tempFile = Files.createTempFile("drydock-review-", ".json");
        } catch (IOException e) {
            return new Rejected("Could not create review payload file: " + e.getMessage());
        }
        try {
            try {
                Files.writeString(tempFile, body, StandardCharsets.UTF_8);
            } catch (IOException e) {
                return new Rejected("Could not write review payload: " + e.getMessage());
            }
            List<String> command = reviewCommand(gh, pr, target, tempFile);
            ProcessResult result;
            try {
                result = ProcessRunner.run(command, root, PROCESS_TIMEOUT);
            } catch (IOException e) {
                LOG.log(Level.INFO, "Could not launch gh to post review for PR " + pr + ": " + e.getMessage());
                return new Rejected("Could not run gh: " + e.getMessage());
            } catch (ProcessTimeoutException e) {
                // A killed POST may already have reached GitHub; saying
                // "nothing was posted" here would be a guess dressed as fact.
                LOG.log(Level.INFO, "gh api POST review for PR " + pr + " timed out after "
                        + PROCESS_TIMEOUT.toSeconds() + "s and was killed");
                return new Rejected("Posting the review to PR #" + pr + " timed out after "
                        + PROCESS_TIMEOUT.toSeconds() + "s. Whether it landed on GitHub is unknown -- check PR #"
                        + pr + " before retrying.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // Same reasoning as the timeout: the child may have run to
                // completion before the interrupt reached it.
                return new Rejected("Posting the review to PR #" + pr + " was interrupted. Whether it landed on "
                        + "GitHub is unknown -- check PR #" + pr + " before retrying.");
            }
            if (result.exitCode() != 0) {
                String excerpt = ProcessRunner.excerpt(result.stderr());
                LOG.log(Level.INFO, "gh api POST review for PR " + pr + " exited " + result.exitCode()
                        + (excerpt.isBlank() ? "" : ": " + excerpt));
                if (isAuthFailure(result.stderr())) {
                    return new Unavailable(excerpt.isBlank() ? "gh is not authenticated" : excerpt);
                }
                return new Rejected(excerpt.isBlank() ? "gh exited " + result.exitCode() : excerpt);
            }
            return parsePosted(result.stdout(), pr);
        } finally {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException e) {
                LOG.log(Level.DEBUG, "Could not delete review payload temp file " + tempFile, e);
            }
        }
    }

    static List<String> reviewCommand(Path gh, int pr, Optional<PullRequestTarget> target, Path payload) {
        List<String> command = new ArrayList<>(List.of(gh.toString(), "api", "--method", "POST"));
        String repository = "{owner}/{repo}";
        if (target.isPresent()) {
            String[] identity = target.get().repository().split("/", 2);
            command.addAll(List.of("--hostname", identity[0]));
            repository = identity[1];
        }
        command.addAll(List.of("repos/" + repository + "/pulls/" + pr + "/reviews", "--input", payload.toString()));
        return List.copyOf(command);
    }

    /**
     * Whether {@code stderr} names an authentication failure rather than GitHub
     * rejecting the request's content. {@code gh api} on an expired/invalid token
     * prints {@code "gh: Bad credentials (HTTP 401)"} (or, run interactively,
     * {@code "HTTP 401: Bad credentials"}); matching on {@code "HTTP 401"} is
     * specific to that failure mode and does not fire for a 404 (no such PR), a
     * 422 (bad anchor -- Task 8's validation exists to pre-empt exactly this),
     * or a 403 (rate limit, also not an auth problem worth telling a human to
     * re-authenticate over).
     */
    private static boolean isAuthFailure(String stderr) {
        return stderr != null && stderr.contains("HTTP 401");
    }

    /** A missing {@code html_url} is still {@link Posted}, with the PR URL substituted, never a crash. */
    private static SubmitOutcome parsePosted(String stdout, int pr) {
        try {
            if (JsonParser.parse(stdout) instanceof JsonObject obj
                    && obj.get("html_url") instanceof JsonString url) {
                return new Posted(url.value());
            }
        } catch (JsonParseException e) {
            LOG.log(Level.DEBUG, "Unparseable gh api review response for PR " + pr, e);
        }
        return new Posted("PR #" + pr);
    }

    /**
     * Empty when {@code gh} is installed and authenticated; otherwise the
     * reason, phrased for a human sheet to show directly. Checks {@code
     * locate()} first (cheap, no process) and only runs {@code gh auth
     * status} when a binary was found -- {@link #isAvailable} cannot tell
     * "missing" from "unauthenticated" on its own.
     */
    public CompletableFuture<Optional<String>> unavailableReason(Path root) {
        return CompletableFuture.supplyAsync(() -> unavailableReasonBlocking(root), executor);
    }

    /** The PR's current head sha, or empty when gh cannot answer. */
    public CompletableFuture<Optional<String>> currentHeadSha(Path root, int pr) {
        return currentHeadSha(root, pr, Optional.empty());
    }

    public CompletableFuture<Optional<String>> currentHeadSha(Path root, int pr, Optional<PullRequestTarget> target) {
        return CompletableFuture.supplyAsync(() -> runGh(root, "view", flags(List.of("--json", "headRefOid"), target), pr)
                .flatMap(GitHubReviewService::parseHeadRefOid), executor);
    }

    /** {@code {"headRefOid":"…"}} to that sha; empty on anything else gh might print. */
    private static Optional<String> parseHeadRefOid(String stdout) {
        try {
            if (JsonParser.parse(stdout) instanceof JsonObject obj
                    && obj.get("headRefOid") instanceof JsonString sha) {
                return Optional.of(sha.value());
            }
        } catch (JsonParseException e) {
            LOG.log(Level.DEBUG, "Unparseable gh pr view headRefOid answer: " + stdout, e);
        }
        return Optional.empty();
    }

    /**
     * Whether the gh user is the PR's author: GitHub accepts only a Comment
     * review from a pull request's author, and refuses Approve and Request
     * changes with a 422. Empty when gh cannot tell either login.
     */
    public CompletableFuture<Optional<Boolean>> authoredByViewer(Path root, int pr, Optional<PullRequestTarget> target) {
        return CompletableFuture.supplyAsync(() -> {
            Optional<String> author = runGh(root, "view", flags(List.of("--json", "author"), target), pr)
                    .flatMap(GitHubReviewService::parseAuthorLogin);
            if (author.isEmpty()) {
                return Optional.<Boolean>empty();
            }
            return viewerLogin(root).map(viewer -> viewer.equalsIgnoreCase(author.get()));
        }, executor);
    }

    /** {@code {"author":{"login":"…"}}} to that login; empty on anything else. */
    static Optional<String> parseAuthorLogin(String stdout) {
        try {
            if (JsonParser.parse(stdout) instanceof JsonObject obj && obj.get("author") instanceof JsonObject author
                    && author.get("login") instanceof JsonString login && !login.value().isBlank()) {
                return Optional.of(login.value());
            }
        } catch (JsonParseException e) {
            LOG.log(Level.DEBUG, "Unparseable gh pr view author answer: " + stdout, e);
        }
        return Optional.empty();
    }

    /** {@code {"login":"…", …}} (gh api user) to that login; empty on anything else. */
    static Optional<String> parseViewerLogin(String stdout) {
        try {
            if (JsonParser.parse(stdout) instanceof JsonObject obj && obj.get("login") instanceof JsonString login
                    && !login.value().isBlank()) {
                return Optional.of(login.value());
            }
        } catch (JsonParseException e) {
            LOG.log(Level.DEBUG, "Unparseable gh api user answer", e);
        }
        return Optional.empty();
    }

    /** The authenticated gh user's login, or empty when gh cannot answer. Blocking. */
    private Optional<String> viewerLogin(Path root) {
        Path gh = locate().orElse(null);
        if (gh == null) {
            return Optional.empty();
        }
        try {
            ProcessResult result = ProcessRunner.run(List.of(gh.toString(), "api", "user"), root, PROCESS_TIMEOUT);
            if (result.exitCode() != 0) {
                LOG.log(Level.INFO, () -> "gh api user exited " + result.exitCode() + ": "
                        + ProcessRunner.excerpt(result.stderr()));
                return Optional.empty();
            }
            return parseViewerLogin(result.stdout());
        } catch (IOException | ProcessTimeoutException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.log(Level.INFO, () -> "gh api user could not run: " + e.getMessage(), e);
            return Optional.empty();
        }
    }

    /** The PR's current unified diff, or empty when gh cannot answer. */
    public CompletableFuture<Optional<String>> pullRequestDiff(Path root, int pr) {
        return pullRequestDiff(root, pr, Optional.empty());
    }

    public CompletableFuture<Optional<String>> pullRequestDiff(Path root, int pr, Optional<PullRequestTarget> target) {
        return CompletableFuture.supplyAsync(() -> runGh(root, "diff", flags(List.of(), target), pr), executor);
    }

    private static List<String> flags(List<String> flags, Optional<PullRequestTarget> target) {
        if (target.isEmpty()) {
            return flags;
        }
        List<String> explicit = new ArrayList<>(flags);
        explicit.addAll(List.of("--repo", target.get().repository()));
        return explicit;
    }

    /**
     * One bounded gh run returning stdout, or empty on any failure -- these
     * are probes a submit can proceed without, so a failure is an empty
     * answer the caller words honestly, never an exception into the UI.
     */
    Optional<String> runGh(Path root, String subcommand, List<String> flags, int pr) {
        Path gh = locate().orElse(null);
        if (gh == null) {
            return Optional.empty();
        }
        return runGhWith(gh, root, subcommand, flags, pr);
    }

    /**
     * {@code gh pr <subcommand> <flags…> -- <pr>}, with {@code gh} already
     * resolved; package-private so the argv is testable with a scripted gh.
     * The {@code pr} subcommand matters: without it gh has no {@code view}
     * or {@code diff} command and answers nothing. {@code --} ends the
     * options before the number (gh rejects {@code --end-of-options}); an
     * integer cannot start with {@code -}, but the rule every spawn here
     * follows costs nothing.
     */
    static Optional<String> runGhWith(Path gh, Path root, String subcommand, List<String> flags, int pr) {
        List<String> arguments = new ArrayList<>(List.of("pr", subcommand));
        arguments.addAll(flags);
        arguments.add("--");
        arguments.add(String.valueOf(pr));
        List<String> command = new ArrayList<>(List.of(gh.toString()));
        command.addAll(arguments);
        try {
            ProcessResult result = ProcessRunner.run(command, root, PROCESS_TIMEOUT);
            if (result.exitCode() != 0) {
                LOG.log(Level.INFO, () -> "gh " + String.join(" ", arguments) + " exited " + result.exitCode()
                        + ": " + ProcessRunner.excerpt(result.stderr()));
                return Optional.empty();
            }
            return Optional.of(result.stdout());
        } catch (IOException | ProcessTimeoutException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.log(Level.INFO, () -> "gh " + String.join(" ", arguments) + " could not run: " + e.getMessage(), e);
            return Optional.empty();
        }
    }

    Optional<String> unavailableReasonBlocking(Path root) {
        Path gh = locate().orElse(null);
        if (gh == null) {
            return Optional.of("gh is not installed");
        }
        try {
            ProcessResult result = ProcessRunner.run(List.of(gh.toString(), "auth", "status"), root, AUTH_TIMEOUT);
            if (result.exitCode() == 0) {
                return Optional.empty();
            }
            String excerpt = ProcessRunner.excerpt(result.stderr().isBlank() ? result.stdout() : result.stderr());
            return Optional.of(excerpt.isBlank() ? "gh is not authenticated" : excerpt);
        } catch (IOException e) {
            return Optional.of("Could not run gh: " + e.getMessage());
        } catch (ProcessTimeoutException e) {
            return Optional.of("gh auth status timed out after " + AUTH_TIMEOUT.toSeconds() + "s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.of("gh auth status was interrupted");
        }
    }

    private Optional<Path> locate() {
        Optional<Path> cached = cachedExecutable;
        if (cached != null) {
            return cached;
        }
        Optional<Path> found = discover();
        cachedExecutable = found;
        return found;
    }

    private static Optional<Path> discover() {
        return GhExecutableLocator.locate(System.getenv("PATH"));
    }

    @Override
    public void close() {
        if (ownsExecutor) {
            executor.shutdown();
        }
    }
}
