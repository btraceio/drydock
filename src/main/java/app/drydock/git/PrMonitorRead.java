package app.drydock.git;

import app.drydock.app.LoginShellEnvironment;
import app.drydock.git.GhCliService.PrInfo.PrLifecycle;
import app.drydock.process.ProcessResult;
import app.drydock.process.ProcessRunner;
import app.drydock.process.ProcessTimeoutException;
import app.drydock.state.json.JsonParseException;
import app.drydock.state.json.JsonParser;
import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonValue.JsonArray;
import app.drydock.state.json.JsonValue.JsonBoolean;
import app.drydock.state.json.JsonValue.JsonNumber;
import app.drydock.state.json.JsonValue.JsonObject;
import app.drydock.state.json.JsonValue.JsonString;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * READ-ONLY state of one pull request as a babysitting monitor polls it.
 * Backed by the GitHub REST API through {@code gh api}, conditionally: every
 * endpoint of a read is sent with the {@code If-None-Match} ETag of its
 * previous answer, and a {@code 304 Not Modified} reuses that previous
 * answer. GitHub does not count an authorized conditional request answered
 * with 304 against the primary rate limit, so a poll during which nothing
 * changed costs no quota -- the property the GraphQL API offers no
 * equivalent of, and the reason this read left {@code gh pr view} (whose
 * full query cost landed on the 5,000 points/hour GraphQL budget every
 * poll, for every engagement, around the clock).
 *
 * <p>One read is six endpoints, all conditional, all keyed by the same
 * repository and PR:</p>
 *
 * <ol>
 * <li>{@code pulls/{n}} -- lifecycle, draft, base/head refs, head commit,
 * mergeability. The head commit it reports gates the next two: check runs
 * and status contexts belong to it.</li>
 * <li>{@code commits/{sha}/check-runs} (paged; each page answers the
 * object {@code {"total_count":…,"check_runs":[…]}}) -- the Actions-side
 * rollup.</li>
 * <li>{@code commits/{sha}/status} -- the legacy status contexts of the
 * same rollup.</li>
 * <li>{@code pulls/{n}/reviews} (paged) -- the actionable reviews.</li>
 * <li>{@code pulls/{n}/comments} (paged) -- inline review comments on diff
 * lines (where reviewers and bots often place findings when a review's own
 * top-level body is empty).</li>
 * <li>{@code issues/{n}/comments} (paged) -- top-level PR conversation
 * comments.</li>
 * </ol>
 *
 * <p>Each endpoint keeps its own ETag and body: CI advancing, reviews
 * arriving and the pull request record itself changing are independent
 * events, and one endpoint's 304 must not freeze another's data. A push
 * moves the head commit, the check endpoints' URLs change with it, and
 * their caches start cold by construction.</p>
 *
 * <p>Unlike {@link GhCliService#branchPullRequests}, a failed read is a
 * {@link PrSnapshot.Failed}, never an empty answer: the monitor keeps its
 * last-known-good state and backs off instead of reading "gh broke" as
 * "nothing changed" or "PR gone". A 304 is not a failure -- it is the
 * endpoint affirming its cached answer is still the answer.</p>
 *
 * <p>Semantics carried over from the {@code gh} CLI integration: the
 * {@code gh} executable is found by {@link GhExecutableLocator#locate}
 * against {@link LoginShellEnvironment#currentRealPath()} once and cached
 * for the instance's lifetime, a not-found result included; the child gets
 * {@link GhCliService#pathWithFallbacks} of the live PATH (inheriting the
 * environment unchanged when that PATH is null); each {@code gh api} run is
 * bounded to {@link #PROCESS_TIMEOUT} and to
 * {@link GhCliService#PR_LIST_MAX_OUTPUT_BYTES} per stream; the repository
 * selector is checked with {@link GhCliService#validRepository} because gh
 * has no {@code --end-of-options}. Unlike {@code gh pr view}, stdin is
 * still discarded: an unattended poller must not wait on a prompt. Same
 * executor/ownership shape as {@link GhCliService}.</p>
 */
public final class PrMonitorRead implements AutoCloseable {

    private static final Logger LOG = System.getLogger(PrMonitorRead.class.getName());

    /** A network query, but bounded: a hung gh must not park the read forever. */
    static final Duration PROCESS_TIMEOUT = Duration.ofSeconds(15);

    /** What {@link Snapshot#mergeStateStatus} reads when the API reported none. */
    public static final String MERGE_STATE_UNKNOWN = "UNKNOWN";

    /** How many reviews one read keeps (the latest). */
    static final int MAX_REVIEWS = 50;

    /** How many inline review comments one read keeps (the latest). */
    static final int MAX_INLINE_COMMENTS = 100;

    /** How many top-level conversation comments one read keeps (the latest). */
    static final int MAX_CONVERSATION_COMMENTS = 50;

    /** Check-run and review pages read {@code per_page=100}. */
    static final int PER_PAGE = 100;

    /** Pages one paged endpoint may read; 5 × 100 check runs per PR is already extreme. */
    static final int MAX_PAGES = 5;

    private static final Pattern RUN_ID = Pattern.compile("/actions/runs/(\\d{1,19})(?!\\d)");

    private static final Pattern COMMIT_SHA = Pattern.compile("[0-9a-f]{40}([0-9a-f]{24})?");

    private static final Pattern STATUS_LINE = Pattern.compile("HTTP/\\S+\\s+(\\d{3})");

    private static final Pattern ETAG_HEADER = Pattern.compile("(?i)etag:\\s*(\\S+)");

    /** The check-runs page's array rides this member of its object answer. */
    private static final String CHECK_RUNS_MEMBER = "check_runs";

    /** The combined-status page's array rides this member of its object answer. */
    private static final String STATUSES_MEMBER = "statuses";

    /**
     * The synthetic check the read adds when the combined status's rollup
     * state is a failure but every status context the read could see is
     * green: the failing context exists but is invisible (beyond the read's
     * page window), and a combined failure with no visible failing context
     * must never read as "every check has concluded and none is failing".
     * The name is stable and honest about what it knows; with no details URL
     * the failure is keyed by the head commit, so a hidden failure that
     * persists across polls is no news until a new push or a recovery.
     */
    public static final String HIDDEN_FAILURE_CHECK_NAME = "commit-status (hidden failing context)";

    /**
     * GitHub's {@code mergeable}, kept three-way: GitHub computes it lazily,
     * so {@code UNKNOWN} means "not computed yet", not "no conflict".
     */
    public enum Mergeable { MERGEABLE, CONFLICTING, UNKNOWN }

    /**
     * One entry of a PR's check rollup.
     *
     * <p>A {@code CheckRun} carries its {@code name}, execution
     * {@code status}, {@code conclusion} and {@code detailsUrl}. A legacy
     * {@code StatusContext} has only a {@code context}, carried as
     * {@code name}, a single {@code state}, carried as {@code status} with
     * an empty {@code conclusion}, and a {@code targetUrl}, carried as
     * {@code detailsUrl}. Strings are GitHub's raw values, upper-cased from
     * the REST spellings ({@code timed_out} {@code ->} {@code TIMED_OUT}), not
     * case-normalised otherwise; an absent or null string is empty, the same
     * thing the API reports for a check run that has not concluded. A check
     * run's workflow name is a GraphQL-only field the REST read does not
     * carry, so it is always empty here.</p>
     */
    public record Check(Kind kind, String name, String status, String conclusion,
                        Optional<String> workflowName, Optional<String> detailsUrl) {
        public enum Kind { CHECK_RUN, STATUS_CONTEXT }

        public Check {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(conclusion, "conclusion");
            Objects.requireNonNull(workflowName, "workflowName");
            Objects.requireNonNull(detailsUrl, "detailsUrl");
        }

        /** The GitHub Actions run id in {@link #detailsUrl}, when it points at one. */
        public Optional<Long> runId() {
            return detailsUrl.flatMap(PrMonitorRead::runIdOf);
        }

        /**
         * The same positive failure signal the rollup always carried: a
         * status context in {@code FAILURE}/{@code ERROR}, or a completed
         * check run concluded {@code FAILURE}/{@code ERROR}.
         */
        public boolean failing() {
            String result = switch (kind) {
                case STATUS_CONTEXT -> status;
                case CHECK_RUN -> "COMPLETED".equals(status) ? conclusion : "";
            };
            return "FAILURE".equals(result) || "ERROR".equals(result);
        }
    }

    /**
     * One actionable review of a pull request: the author's login, the
     * review state ({@code APPROVED}, {@code CHANGES_REQUESTED},
     * {@code COMMENTED}; only these are carried -- a {@code PENDING} review
     * is invisible to others and a {@code DISMISSED} one is withdrawn), the
     * submission timestamp (the API's raw value, empty when none was
     * reported) and the body, flattened by no one: the monitor's rules quote
     * a capped one-line excerpt of it. {@code authorType} is GitHub's raw
     * {@code user.type} ({@code "Bot"} marks a GitHub App bot account).
     * Strings the API left null are empty.
     */
    public record Review(String author, String state, String submittedAt, String body,
                         String authorAssociation, String authorType) {
        public Review {
            Objects.requireNonNull(author, "author");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(submittedAt, "submittedAt");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(authorAssociation, "authorAssociation");
            Objects.requireNonNull(authorType, "authorType");
        }

        /** A review whose author type GitHub did not report: a bot only by its login suffix. */
        public Review(String author, String state, String submittedAt, String body, String authorAssociation) {
            this(author, state, submittedAt, body, authorAssociation, "");
        }

        /** A review whose author GitHub did not report: never trusted, a bot only by its login suffix. */
        public Review(String author, String state, String submittedAt, String body) {
            this(author, state, submittedAt, body, "", "");
        }

        /** Whether the author is a repository collaborator; see {@link #isCollaborator}. */
        public boolean trustedAuthor() {
            return isCollaborator(authorAssociation);
        }

        /**
         * Whether the author is a GitHub App bot account; see
         * {@link PrMonitorRead#isBotAuthor}. A bot's review is quoted to the
         * babysitter like a collaborator's, still as untrusted data -- the
         * same rule as for its comments ({@link PrComment#botAuthor()}).
         */
        public boolean botAuthor() {
            return isBotAuthor(authorType, author);
        }
    }

    /**
     * Whether a GitHub {@code author_association} marks a repository
     * collaborator ({@code OWNER}, {@code MEMBER}, {@code COLLABORATOR}).
     * Anything else, including a missing value, is an outsider. Only
     * collaborator text and GitHub App bot text (see {@link #isBotAuthor},
     * {@link PrComment#botAuthor()}, {@link Review#botAuthor()}) reaches the
     * babysitter -- quoted, and bot text only as untrusted data; any other
     * outsider's review or comment text is withheld.
     */
    public static boolean isCollaborator(String authorAssociation) {
        return "OWNER".equals(authorAssociation) || "MEMBER".equals(authorAssociation)
                || "COLLABORATOR".equals(authorAssociation);
    }

    /**
     * Whether an author is a GitHub App bot account: GitHub's own
     * {@code user.type} marker ({@code "Bot"}), else the reserved
     * {@code [bot]} login suffix (ordinary usernames cannot contain
     * {@code [}, so the suffix must END the login -- {@code [bot]} elsewhere
     * marks nothing). Machine authors read as non-collaborators (they hold
     * no collaborator association), but their text is quoted to the
     * babysitter like a collaborator's, still as untrusted data.
     */
    public static boolean isBotAuthor(String authorType, String login) {
        return "Bot".equals(authorType) || login.endsWith("[bot]");
    }

    /**
     * One comment on a pull request: either an inline diff review comment
     * ({@code pulls/{n}/comments}) or a top-level PR conversation comment
     * ({@code issues/{n}/comments}). {@code id} is GitHub's positive comment
     * id (used both to diff comments across polls without waking on in-place
     * bot edits, and to address replies to inline comments); {@code path},
     * {@code line} and {@code inReplyToId} are present only for inline
     * comments when GitHub reports them. {@code authorType} is GitHub's raw
     * {@code user.type} ({@code "Bot"} marks a GitHub App bot account).
     */
    public record PrComment(Kind kind, long id, String author, String createdAt, String body,
                            Optional<String> path, OptionalInt line, OptionalLong inReplyToId,
                            String authorAssociation, String authorType) {
        public enum Kind { INLINE, CONVERSATION }

        /** A comment whose author GitHub did not report: never trusted, never a bot. */
        public PrComment(Kind kind, long id, String author, String createdAt, String body,
                         Optional<String> path, OptionalInt line, OptionalLong inReplyToId) {
            this(kind, id, author, createdAt, body, path, line, inReplyToId, "", "");
        }

        /** Whether the author is a repository collaborator; see {@link PrMonitorRead#isCollaborator}. */
        public boolean trustedAuthor() {
            return isCollaborator(authorAssociation);
        }

        /**
         * Whether the author is a GitHub App bot account; see
         * {@link PrMonitorRead#isBotAuthor}. A bot's comment is quoted to the
         * babysitter like a collaborator's, still as untrusted data -- the
         * same rule as for its reviews ({@link Review#botAuthor()}).
         */
        public boolean botAuthor() {
            return isBotAuthor(authorType, author);
        }

        public PrComment {
            Objects.requireNonNull(kind, "kind");
            if (id <= 0) {
                throw new IllegalArgumentException("id must be positive: " + id);
            }
            Objects.requireNonNull(author, "author");
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(line, "line");
            Objects.requireNonNull(inReplyToId, "inReplyToId");
            Objects.requireNonNull(authorAssociation, "authorAssociation");
            Objects.requireNonNull(authorType, "authorType");
        }
    }

    /** The outcome of one read; {@link Failed} is distinct from every answer the API gave. */
    public sealed interface PrSnapshot {
        /**
         * The API answered. {@code mergeStateStatus} is the raw
         * {@code mergeable_state} upper-cased ({@code BEHIND}, {@code DIRTY},
         * {@code BLOCKED}, {@code UNSTABLE}, {@code CLEAN}, ...) or
         * {@link PrMonitorRead#MERGE_STATE_UNKNOWN}. An empty {@code checks}
         * means the PR reports no checks, never that they passed.
         */
        record Snapshot(int prNumber, PrLifecycle lifecycle, boolean draft, String baseRefName,
                        String headRefName, String headRefOid, Mergeable mergeable, String mergeStateStatus,
                        List<Check> checks, List<Review> reviews, List<PrComment> comments) implements PrSnapshot {
            public Snapshot {
                if (prNumber <= 0) {
                    throw new IllegalArgumentException("prNumber must be positive");
                }
                Objects.requireNonNull(lifecycle, "lifecycle");
                Objects.requireNonNull(baseRefName, "baseRefName");
                Objects.requireNonNull(headRefName, "headRefName");
                Objects.requireNonNull(headRefOid, "headRefOid");
                Objects.requireNonNull(mergeable, "mergeable");
                if (mergeStateStatus == null || mergeStateStatus.isBlank()) {
                    throw new IllegalArgumentException("mergeStateStatus must not be blank");
                }
                checks = List.copyOf(checks);
                reviews = List.copyOf(reviews);
                comments = List.copyOf(comments);
            }

            /** Convenience constructor with no comments. */
            public Snapshot(int prNumber, PrLifecycle lifecycle, boolean draft, String baseRefName,
                            String headRefName, String headRefOid, Mergeable mergeable, String mergeStateStatus,
                            List<Check> checks, List<Review> reviews) {
                this(prNumber, lifecycle, draft, baseRefName, headRefName, headRefOid, mergeable, mergeStateStatus,
                        checks, reviews, List.of());
            }
        }

        /** No gh on PATH or in the known fallbacks, as {@link GhCliService.PullRequestListing.Unsupported}. */
        record Unsupported() implements PrSnapshot { }

        /** gh is here and did not answer, or answered something unusable. */
        record Failed(String message) implements PrSnapshot {
            public Failed {
                Objects.requireNonNull(message, "message");
            }
        }
    }

    /**
     * The pull-request core one {@code pulls/{n}} answer carries, between
     * the fetch and the snapshot assembly.
     */
    record Core(PrLifecycle lifecycle, boolean draft, String baseRefName, String headRefName,
                String headRefOid, Mergeable mergeable, String mergeStateStatus) { }

    /** One cached endpoint answer: its ETag and the body that ETag affirms. */
    record CachedResponse(String etag, String body) {
        public CachedResponse {
            Objects.requireNonNull(etag, "etag");
            Objects.requireNonNull(body, "body");
        }
    }

    /** One conditional endpoint answer: the body, and whether it was freshly fetched (a 200), not a 304. */
    record FetchedAnswer(String body, boolean fresh) { }

    /** A read gave up: any endpoint that neither answered nor reaffirmed its cache fails the whole read. */
    static final class Unusable extends RuntimeException {
        Unusable(String message) {
            super(message);
        }
    }

    /** The repository selector translated to a REST path prefix and, when HOST/OWNER/REPO, a hostname. */
    private record RepoSpec(String prefix, Optional<String> host) {

        static RepoSpec of(Optional<String> repository) {
            if (repository.isEmpty()) {
                // No repository configured: gh api expands {owner}/{repo} from
                // the cwd's git remote (a bare "pulls/N" hits /pulls/N -> 404).
                return new RepoSpec("repos/{owner}/{repo}", Optional.empty());
            }
            String[] parts = repository.get().split("/", -1);
            return parts.length == 3
                    ? new RepoSpec("repos/" + parts[1] + "/" + parts[2], Optional.of(parts[0]))
                    : new RepoSpec("repos/" + parts[0] + "/" + parts[1], Optional.empty());
        }

        /** {@code tail} under this repository: {@code repos/o/r/…} or {@code repos/{owner}/{repo}/…}. */
        String resolve(String tail) {
            return prefix + "/" + tail;
        }
    }

    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final ConcurrentHashMap<String, CachedResponse> etags = new ConcurrentHashMap<>();
    private volatile Optional<Path> cachedExecutable;

    public PrMonitorRead() {
        this(Executors.newVirtualThreadPerTaskExecutor(), true);
    }

    /** For tests/callers that want to supply their own executor (and own its shutdown). */
    public PrMonitorRead(ExecutorService executor) {
        this(executor, false);
    }

    private PrMonitorRead(ExecutorService executor, boolean ownsExecutor) {
        this.executor = executor;
        this.ownsExecutor = ownsExecutor;
    }

    /**
     * Reads PR {@code prNumber} with {@code root} as cwd ({@code gh}
     * resolves the repository from it unless {@code repository} names one).
     *
     * @throws IllegalArgumentException when {@code prNumber} is not positive
     */
    public CompletableFuture<PrSnapshot> read(Path root, Optional<String> repository, int prNumber) {
        requirePositive(prNumber);
        Objects.requireNonNull(repository, "repository");
        return CompletableFuture.supplyAsync(
                () -> readWith(locate(), root, repository, prNumber, PROCESS_TIMEOUT, etags), executor);
    }

    /**
     * The read with {@code gh} already looked up (empty: not installed) and
     * the instance's ETag cache at hand; static so the endpoints, the
     * conditional-request behavior and the failure answers are testable with
     * a scripted gh. Sequential on purpose: four bounded gh runs at a poll a
     * minute apart are cheap, and a read that stays inside one thread needs
     * no coordination of its cache writes.
     */
    static PrSnapshot readWith(Optional<Path> located, Path root, Optional<String> repository, int prNumber,
                               Duration timeout, Map<String, CachedResponse> etags) {
        requirePositive(prNumber);
        Path gh = located.orElse(null);
        if (gh == null) {
            return new PrSnapshot.Unsupported();
        }
        if (repository.filter(value -> !GhCliService.validRepository(value)).isPresent()) {
            return failed(prNumber, "The configured GitHub repository is not OWNER/REPO or HOST/OWNER/REPO");
        }
        RepoSpec repo = RepoSpec.of(repository);
        try {
            Core core = parsePullCore(conditionalGet(gh, root,
                    repo.resolve("pulls/" + prNumber), timeout, repo.host(), false, etags).body());
            // A push moves the head commit; the commit-scoped endpoints' URLs
            // change with it and their old cache entries become unreachable
            // dead weight -- drop them here, while the map is small.
            pruneCommitScopes(etags, root, core.headRefOid());
            List<Check> checks = new ArrayList<>(parseCheckRunEntries(pagedEntries(gh, root, repo,
                    repo.resolve("commits/" + core.headRefOid() + "/check-runs"),
                    timeout, Optional.of(CHECK_RUNS_MEMBER), etags)));
            checks.addAll(assembleChecks(List.of(), readCombinedStatus(gh, root, repo,
                    repo.resolve("commits/" + core.headRefOid() + "/status"), timeout, etags)));
            List<Review> reviews = parseReviewEntries(pagedEntries(gh, root, repo,
                    repo.resolve("pulls/" + prNumber + "/reviews"), timeout, Optional.empty(), etags));
            List<PrComment> comments = new ArrayList<>(parseInlineCommentEntries(pagedEntries(gh, root, repo,
                    repo.resolve("pulls/" + prNumber + "/comments"), timeout, Optional.empty(), etags)));
            comments.addAll(parseConversationCommentEntries(pagedEntries(gh, root, repo,
                    repo.resolve("issues/" + prNumber + "/comments"), timeout, Optional.empty(), etags)));
            return new PrSnapshot.Snapshot(prNumber, core.lifecycle(), core.draft(), core.baseRefName(),
                    core.headRefName(), core.headRefOid(), core.mergeable(), core.mergeStateStatus(),
                    checks, reviews, comments);
        } catch (Unusable e) {
            return failed(prNumber, e.getMessage());
        }
    }

    /**
     * Drops this root's commit-scoped cache entries that no longer name the
     * current head commit. Every push moves the sha, the old pages' URLs die
     * with it, and a monitor watching engagements around the clock would
     * otherwise accumulate one dead multi-page body per push, forever: the
     * two commit-scoped endpoints are also the read's largest responses.
     */
    private static void pruneCommitScopes(Map<String, CachedResponse> etags, Path root, String headSha) {
        String rootPrefix = root + "\n";
        etags.keySet().removeIf(key -> {
            if (!key.startsWith(rootPrefix)) {
                return false;
            }
            // Key shape: root, host (possibly empty), path -- each on its own line.
            String rest = key.substring(rootPrefix.length());
            int hostEnd = rest.indexOf('\n');
            String path = hostEnd < 0 ? "" : rest.substring(hostEnd + 1);
            boolean commitScoped = path.startsWith("commits/") || path.contains("/commits/");
            return commitScoped && !path.contains(headSha);
        });
    }

    /**
     * One paged endpoint's entries, read page by page. Pages are read in
     * order until one comes back short; each page's ETag is its own, and a
     * 304 page serves its cached body, so a poll of an unchanged long list
     * reads all its pages at no quota cost.
     *
     * <p>When the first page comes back as a fresh 200, the list has moved
     * under the cache, and the later pages of this read are fetched
     * unconditionally: a stale 304 page beside a fresh page 1 duplicates
     * every entry that moved between the two pages' windows and drops those
     * that left, and the monitor diffs exactly these lists. The forced
     * pages still store their fresh ETags, so the next unchanged poll is
     * conditional again.</p>
     *
     * <p>{@code member} selects the array inside an object answer (the
     * check-runs endpoint answers {@code {"total_count":…,"check_runs":[…]}});
     * an empty member reads a top-level array (the reviews endpoint). A page
     * without the expected shape fails the read -- a garbled page must not
     * read as an empty list. Still-full pages after {@link #MAX_PAGES} end
     * the read with a WARNING: a silently truncated check list could hide a
     * failing check from the monitor.</p>
     */
    private static List<JsonValue> pagedEntries(Path gh, Path root, RepoSpec repo, String path, Duration timeout,
                                                Optional<String> member, Map<String, CachedResponse> etags) {
        List<JsonValue> entries = new ArrayList<>();
        boolean firstPageFresh = false;
        for (int page = 1; page <= MAX_PAGES; page++) {
            FetchedAnswer answer = conditionalGet(gh, root, path + "?per_page=" + PER_PAGE + "&page=" + page,
                    timeout, repo.host(), page > 1 && firstPageFresh, etags);
            JsonValue parsed;
            try {
                parsed = JsonParser.parse(answer.body().strip());
            } catch (JsonParseException | NumberFormatException e) {
                throw new Unusable("gh api " + path + " returned a page that could not be parsed: " + e.getMessage());
            }
            JsonValue selected = parsed instanceof JsonObject obj && member.isPresent()
                    ? obj.get(member.get())
                    : parsed;
            if (!(selected instanceof JsonArray array)) {
                throw new Unusable("gh api " + path + " returned a page whose "
                        + (member.isEmpty() ? "body" : member.get() + " member")
                        + " was not a JSON array");
            }
            if (page == 1) {
                firstPageFresh = answer.fresh();
            }
            entries.addAll(array.elements());
            if (array.elements().size() < PER_PAGE) {
                return entries;
            }
        }
        LOG.log(Level.WARNING, "gh api " + path + " still returned full pages after " + MAX_PAGES
                + " pages; the read is truncated at " + (MAX_PAGES * PER_PAGE) + " entries");
        return entries;
    }

    /**
     * One conditional GET through {@code gh api --include}: a 200 returns
     * the fresh body (its ETag stored), a 304 the cached body the ETag
     * affirms, anything else an {@link Unusable}. gh exits non-zero on a 304
     * (it is not a 2xx) with the headers on stdout and no body -- the status
     * line, not the exit code, says which answer came back.
     *
     * <p>{@code forceFresh} sends no {@code If-None-Match}, so the server
     * must answer the body in full; the answer's ETag is still stored, so
     * the next unchanged poll is conditional again. A 200 whose answer
     * carries no ETag still answers the read -- a proxy or an enterprise
     * host that strips the header must not turn every poll into a failure --
     * it just caches nothing, and every poll of that endpoint reads it in
     * full.</p>
     */
    private static FetchedAnswer conditionalGet(Path gh, Path root, String path, Duration timeout,
                                                Optional<String> host, boolean forceFresh,
                                                Map<String, CachedResponse> etags) {
        // The hostname rides the cache key: two hosts serving the same
        // owner/repo path must never reuse each other's validators.
        String key = root + "\n" + host.orElse("") + "\n" + path;
        CachedResponse cached = forceFresh ? null : etags.get(key);
        List<String> command = new ArrayList<>(List.of(gh.toString(), "api", path, "--include"));
        host.ifPresent(value -> {
            command.add("--hostname");
            command.add(value);
        });
        if (cached != null) {
            command.add("-H");
            command.add("If-None-Match: " + cached.etag());
        }
        ProcessResult result;
        try {
            result = ProcessRunner.run(command, options(root, timeout), GhCliService.PR_LIST_MAX_OUTPUT_BYTES);
        } catch (IOException e) {
            throw new Unusable("gh api " + path + " did not run to completion: " + e.getMessage());
        } catch (ProcessTimeoutException e) {
            throw new Unusable("gh api " + path + " timed out after " + timeout.toSeconds() + "s and was killed");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unusable("gh api " + path + " was interrupted");
        }
        if (result == null) {
            throw new Unusable("gh api " + path + " did not run to completion");
        }
        String stdout = result.stdout();
        Matcher status = STATUS_LINE.matcher(stdout);
        int code = status.find() ? Integer.parseInt(status.group(1)) : 0;
        if (code == 304) {
            if (cached == null) {
                throw new Unusable("gh api " + path + " answered 304 without a request ETag");
            }
            return new FetchedAnswer(cached.body(), false);
        }
        if (code == 200) {
            String body = bodyAfterHeaders(stdout);
            etagOf(stdout).ifPresent(etag -> etags.put(key, new CachedResponse(etag, body)));
            return new FetchedAnswer(body, true);
        }
        String excerpt = ProcessRunner.excerpt(result.stderr());
        throw new Unusable(excerpt.isBlank()
                ? "gh api " + path + " exited " + result.exitCode() + (code == 0 ? "" : " with HTTP " + code)
                : excerpt);
    }

    /** The request body of a {@code gh api --include} answer: everything after the first blank line. */
    static String bodyAfterHeaders(String stdout) {
        int lf = stdout.indexOf("\n\n");
        int crlf = stdout.indexOf("\r\n\r\n");
        int separator = lf < 0 ? crlf : crlf < 0 ? lf : Math.min(lf, crlf);
        if (separator < 0) {
            return "";
        }
        return stdout.substring(separator + (stdout.startsWith("\r\n\r\n", separator) ? 4 : 2));
    }

    /** The {@code Etag} response header of a {@code gh api --include} answer, value with its quotes. */
    static Optional<String> etagOf(String stdout) {
        for (String line : stdout.split("\n", -1)) {
            if (line.isBlank()) {
                break;
            }
            Matcher etag = ETAG_HEADER.matcher(line);
            if (etag.lookingAt()) {
                return Optional.of(etag.group(1).strip());
            }
        }
        return Optional.empty();
    }

    /**
     * The pure half of the {@code pulls/{n}} answer: REST field names and
     * spellings to the core. The base and head ref names must be non-blank
     * and the head sha a full lowercase hex commit id, else the read fails:
     * the monitor detects pushes by the head commit, and a made-up value
     * would read as one. REST reports {@code merged} beside the
     * {@code open}/{@code closed} state; a merged pull request is the
     * MERGED lifecycle, not CLOSED.
     */
    static Core parsePullCore(String body) {
        JsonValue parsed;
        try {
            parsed = JsonParser.parse(body);
        } catch (JsonParseException | NumberFormatException e) {
            throw new Unusable("the pull request answer could not be parsed: " + e.getMessage());
        }
        if (!(parsed instanceof JsonObject obj)) {
            throw new Unusable("the pull request answer was not a JSON object");
        }
        Optional<String> base = nonBlank(obj.get("base") instanceof JsonObject b ? b.get("ref") : null);
        Optional<String> head = nonBlank(obj.get("head") instanceof JsonObject h ? h.get("ref") : null);
        Optional<String> sha = nonBlank(obj.get("head") instanceof JsonObject h ? h.get("sha") : null)
                .filter(value -> COMMIT_SHA.matcher(value).matches());
        if (base.isEmpty() || head.isEmpty() || sha.isEmpty()) {
            throw new Unusable("the pull request answer had no usable base ref, head ref or head commit");
        }
        boolean merged = obj.get("merged") instanceof JsonBoolean m && m.value();
        String state = obj.get("state") instanceof JsonString s ? s.value() : "";
        PrLifecycle lifecycle = merged ? PrLifecycle.MERGED
                : "open".equals(state) ? PrLifecycle.OPEN
                : "closed".equals(state) ? PrLifecycle.CLOSED : PrLifecycle.UNKNOWN;
        boolean draft = obj.get("draft") instanceof JsonBoolean d && d.value();
        Mergeable mergeable;
        if (obj.get("mergeable") instanceof JsonBoolean m) {
            mergeable = m.value() ? Mergeable.MERGEABLE : Mergeable.CONFLICTING;
        } else {
            mergeable = Mergeable.UNKNOWN;
        }
        String mergeState = nonBlank(obj.get("mergeable_state"))
                .map(value -> value.toUpperCase(Locale.ROOT))
                .orElse(MERGE_STATE_UNKNOWN);
        return new Core(lifecycle, draft, base.get(), head.get(), sha.get(), mergeable, mergeState);
    }

    /**
     * The pure half of a {@code check-runs} answer: check runs to rollup
     * entries. REST carries no workflow name; entries that are not objects
     * are skipped; a malformed body is no checks.
     */
    static List<Check> parseCheckRuns(String body) {
        return parseCheckRunEntries(arrayEntries(body, Optional.of(CHECK_RUNS_MEMBER)));
    }

    /** The entries half of {@link #parseCheckRuns}: the paged read feeds these directly. */
    static List<Check> parseCheckRunEntries(List<JsonValue> entries) {
        List<Check> checks = new ArrayList<>();
        for (JsonValue entry : entries) {
            if (!(entry instanceof JsonObject run)) {
                continue;
            }
            checks.add(new Check(Check.Kind.CHECK_RUN, string(run.get("name")),
                    string(run.get("status")).toUpperCase(Locale.ROOT),
                    string(run.get("conclusion")).toUpperCase(Locale.ROOT),
                    Optional.empty(), nonBlank(run.get("details_url"))));
        }
        return checks;
    }

    /**
     * One combined-status answer: the rollup {@code state} ({@code success},
     * {@code pending}, {@code failure}, {@code error}) and the status
     * contexts the read could see.
     */
    record CombinedStatus(String state, List<Check> statuses) {
        CombinedStatus {
            Objects.requireNonNull(state, "state");
            statuses = List.copyOf(statuses);
        }
    }

    /** The pure half of a {@code status} answer: legacy status contexts to rollup entries. */
    static List<Check> parseStatuses(String body) {
        return parseStatusEntries(arrayEntries(body, Optional.of(STATUSES_MEMBER)));
    }

    /** The entries half of {@link #parseStatuses}. */
    static List<Check> parseStatusEntries(List<JsonValue> entries) {
        List<Check> checks = new ArrayList<>();
        for (JsonValue entry : entries) {
            if (!(entry instanceof JsonObject status)) {
                continue;
            }
            checks.add(new Check(Check.Kind.STATUS_CONTEXT, string(status.get("context")),
                    string(status.get("state")).toUpperCase(Locale.ROOT), "",
                    Optional.empty(), nonBlank(status.get("target_url"))));
        }
        return checks;
    }

    /**
     * The paged {@code commits/{sha}/status} read: the combined rollup
     * {@code state} (the page-1 object field) and every status context of
     * every page. The combined status answer truncates its {@code statuses}
     * array to one page whatever {@code total_count} says, so a read that
     * takes only the first page silently drops the oldest contexts -- the
     * exact window a rarely-updated gate status falls out of while newer
     * statuses keep arriving (PR #1127: the failing codeowner gate was
     * invisible behind 30 newer green statuses, and the monitor read 130
     * green checks while CI was red). Pages are read like every paged
     * endpoint until one comes back short; still-full pages after
     * {@link #MAX_PAGES} end the read with a WARNING, and the rollup state
     * cross-check in {@link #assembleChecks} still reports a hidden
     * failure.
     */
    static CombinedStatus readCombinedStatus(Path gh, Path root, RepoSpec repo, String path, Duration timeout,
                                             Map<String, CachedResponse> etags) {
        String state = "";
        long total = -1;
        List<Check> statuses = new ArrayList<>();
        boolean firstPageFresh = false;
        for (int page = 1; page <= MAX_PAGES; page++) {
            FetchedAnswer answer = conditionalGet(gh, root, path + "?per_page=" + PER_PAGE + "&page=" + page,
                    timeout, repo.host(), page > 1 && firstPageFresh, etags);
            JsonValue parsed;
            try {
                parsed = JsonParser.parse(answer.body().strip());
            } catch (JsonParseException | NumberFormatException e) {
                throw new Unusable("gh api " + path + " returned a page that could not be parsed: " + e.getMessage());
            }
            if (!(parsed instanceof JsonObject obj)) {
                throw new Unusable("gh api " + path + " returned a page that was not a JSON object");
            }
            if (page == 1) {
                state = string(obj.get("state")).toUpperCase(Locale.ROOT);
                firstPageFresh = answer.fresh();
            }
            JsonValue selected = obj.get(STATUSES_MEMBER);
            if (!(selected instanceof JsonArray array)) {
                throw new Unusable("gh api " + path + " returned a page whose " + STATUSES_MEMBER
                        + " member was not a JSON array");
            }
            statuses.addAll(parseStatusEntries(array.elements()));
            // The answer names its real size in total_count: read pages until
            // it is covered, even when a page comes back short (the combined
            // status truncates its array at GitHub's own page size, so a
            // short page is NOT proof the list ended). A host that reports
            // no total falls back to the short-page rule the other paged
            // endpoints use.
            long reported = positiveLong(obj.get("total_count")).orElse(-1);
            if (reported >= 0) {
                total = reported;
            }
            if (total >= 0 ? statuses.size() >= total : array.elements().size() < PER_PAGE) {
                return new CombinedStatus(state, statuses);
            }
        }
        LOG.log(Level.WARNING, "gh api " + path + " still returned full status pages after " + MAX_PAGES
                + " pages; the read is truncated at " + (MAX_PAGES * PER_PAGE) + " entries");
        return new CombinedStatus(state, statuses);
    }

    /**
     * The check rollup of one read: every check run and every visible
     * status context, plus the hidden-failure check when the combined
     * status's rollup state is a failure that none of the visible contexts
     * explains (see {@link #HIDDEN_FAILURE_CHECK_NAME}).
     */
    static List<Check> assembleChecks(List<Check> checkRuns, CombinedStatus combined) {
        List<Check> checks = new ArrayList<>(checkRuns);
        checks.addAll(combined.statuses());
        boolean visibleFailure = combined.statuses().stream()
                .anyMatch(check -> check.kind() == Check.Kind.STATUS_CONTEXT && check.failing());
        if (("FAILURE".equals(combined.state()) || "ERROR".equals(combined.state())) && !visibleFailure) {
            checks.add(new Check(Check.Kind.STATUS_CONTEXT, HIDDEN_FAILURE_CHECK_NAME, combined.state(), "",
                    Optional.empty(), Optional.empty()));
        }
        return checks;
    }

    /**
     * The pure half of a {@code reviews} page list, oldest order kept,
     * capped at {@link #MAX_REVIEWS} LATEST ones: a monitor diffs review
     * sets, so the ones it may drop are the oldest. Entries that are not
     * objects, or whose state is not actionable (anything but
     * {@code APPROVED}, {@code CHANGES_REQUESTED} and {@code COMMENTED}),
     * are skipped.
     */
    static List<Review> parseReviews(String body) {
        return parseReviewEntries(arrayEntries(body, Optional.empty()));
    }

    /**
     * The entries half of {@link #parseReviews}, oldest order kept, capped
     * at {@link #MAX_REVIEWS} LATEST ones: a monitor diffs review sets, so
     * the ones it may drop are the oldest. Entries that are not objects, or
     * whose state is not actionable (anything but {@code APPROVED},
     * {@code CHANGES_REQUESTED} and {@code COMMENTED}), are skipped.
     */
    static List<Review> parseReviewEntries(List<JsonValue> entries) {
        List<Review> reviews = new ArrayList<>();
        for (JsonValue entry : entries) {
            if (!(entry instanceof JsonObject review)) {
                continue;
            }
            String state = string(review.get("state"));
            if (!"APPROVED".equals(state) && !"CHANGES_REQUESTED".equals(state) && !"COMMENTED".equals(state)) {
                continue;
            }
            JsonObject who = review.get("user") instanceof JsonObject user ? user : null;
            String author = who != null ? string(who.get("login")) : "";
            String authorType = who != null ? string(who.get("type")) : "";
            reviews.add(new Review(author, state, string(review.get("submitted_at")), string(review.get("body")),
                    string(review.get("author_association")), authorType));
        }
        return reviews.size() > MAX_REVIEWS ? List.copyOf(reviews.subList(reviews.size() - MAX_REVIEWS,
                reviews.size())) : List.copyOf(reviews);
    }

    /** The pure half of a {@code pulls/{n}/comments} body: inline diff review comments, capped at latest. */
    static List<PrComment> parseInlineComments(String body) {
        return parseInlineCommentEntries(arrayEntries(body, Optional.empty()));
    }

    /** The entries half of {@link #parseInlineComments}, oldest order kept, capped at {@link #MAX_INLINE_COMMENTS}. */
    static List<PrComment> parseInlineCommentEntries(List<JsonValue> entries) {
        List<PrComment> comments = new ArrayList<>();
        for (JsonValue entry : entries) {
            if (!(entry instanceof JsonObject obj)) {
                continue;
            }
            OptionalLong id = positiveLong(obj.get("id"));
            if (id.isEmpty()) {
                continue;
            }
            String author = obj.get("user") instanceof JsonObject who ? string(who.get("login")) : "";
            OptionalInt line = positiveInt(obj.get("line"));
            if (line.isEmpty()) {
                line = positiveInt(obj.get("original_line"));
            }
            comments.add(new PrComment(PrComment.Kind.INLINE, id.getAsLong(), author,
                    string(obj.get("created_at")), string(obj.get("body")),
                    nonBlank(obj.get("path")), line, positiveLong(obj.get("in_reply_to_id")),
                    string(obj.get("author_association")),
                    obj.get("user") instanceof JsonObject who ? string(who.get("type")) : ""));
        }
        return comments.size() > MAX_INLINE_COMMENTS
                ? List.copyOf(comments.subList(comments.size() - MAX_INLINE_COMMENTS, comments.size()))
                : List.copyOf(comments);
    }

    /** The pure half of an {@code issues/{n}/comments} body: PR conversation comments, capped at latest. */
    static List<PrComment> parseConversationComments(String body) {
        return parseConversationCommentEntries(arrayEntries(body, Optional.empty()));
    }

    /** The entries half of {@link #parseConversationComments}, oldest order kept, capped at {@link #MAX_CONVERSATION_COMMENTS}. */
    static List<PrComment> parseConversationCommentEntries(List<JsonValue> entries) {
        List<PrComment> comments = new ArrayList<>();
        for (JsonValue entry : entries) {
            if (!(entry instanceof JsonObject obj)) {
                continue;
            }
            OptionalLong id = positiveLong(obj.get("id"));
            if (id.isEmpty()) {
                continue;
            }
            String author = obj.get("user") instanceof JsonObject who ? string(who.get("login")) : "";
            comments.add(new PrComment(PrComment.Kind.CONVERSATION, id.getAsLong(), author,
                    string(obj.get("created_at")), string(obj.get("body")),
                    Optional.empty(), OptionalInt.empty(), OptionalLong.empty(),
                    string(obj.get("author_association")),
                    obj.get("user") instanceof JsonObject who ? string(who.get("type")) : ""));
        }
        return comments.size() > MAX_CONVERSATION_COMMENTS
                ? List.copyOf(comments.subList(comments.size() - MAX_CONVERSATION_COMMENTS, comments.size()))
                : List.copyOf(comments);
    }

    private static OptionalLong positiveLong(JsonValue value) {
        if (!(value instanceof JsonNumber num)) {
            return OptionalLong.empty();
        }
        try {
            long parsed = Long.parseLong(num.literal());
            return parsed > 0 ? OptionalLong.of(parsed) : OptionalLong.empty();
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    private static OptionalInt positiveInt(JsonValue value) {
        OptionalLong parsed = positiveLong(value);
        if (parsed.isEmpty() || parsed.getAsLong() > Integer.MAX_VALUE) {
            return OptionalInt.empty();
        }
        return OptionalInt.of((int) parsed.getAsLong());
    }

    /**
     * A page body's entries, leniently: an unparseable body, or one whose
     * expected array (top-level, or inside {@code member}) is missing, is no
     * entries. The paged read enforces the shape itself, with a failure;
     * this lenient half serves the pure parse functions.
     */
    private static List<JsonValue> arrayEntries(String body, Optional<String> member) {
        JsonValue parsed;
        try {
            parsed = JsonParser.parse(body.strip());
        } catch (JsonParseException | NumberFormatException e) {
            return List.of();
        }
        JsonValue selected = parsed instanceof JsonObject obj && member.isPresent()
                ? obj.get(member.get())
                : parsed;
        return selected instanceof JsonArray array ? array.elements() : List.of();
    }

    /** The positive run id in an Actions URL ({@code .../actions/runs/<id>/job/<id>}). */
    private static Optional<Long> runIdOf(String url) {
        Matcher matcher = RUN_ID.matcher(url);
        if (!matcher.find()) {
            return Optional.empty();
        }
        try {
            long id = Long.parseLong(matcher.group(1));
            return id > 0 ? Optional.of(id) : Optional.empty();
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static String string(JsonValue value) {
        return value instanceof JsonString s ? s.value() : "";
    }

    private static Optional<String> nonBlank(JsonValue value) {
        return value instanceof JsonString s && !s.value().isBlank() ? Optional.of(s.value()) : Optional.empty();
    }

    private static PrSnapshot.Failed failed(int prNumber, String message) {
        LOG.log(Level.WARNING, "Could not read PR #" + prNumber + ": " + message);
        return new PrSnapshot.Failed(message);
    }

    private static void requirePositive(int prNumber) {
        if (prNumber <= 0) {
            throw new IllegalArgumentException("Use a positive PR number");
        }
    }

    private static ProcessRunner.Options options(Path workingDirectory, Duration timeout) {
        String rawPath = LoginShellEnvironment.currentRealPath();
        Map<String, String> environment = rawPath == null
                ? Map.of() : Map.of("PATH", GhCliService.pathWithFallbacks(rawPath));
        return new ProcessRunner.Options(workingDirectory, timeout, true, environment);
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
