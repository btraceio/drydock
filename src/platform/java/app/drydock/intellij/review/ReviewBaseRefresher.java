package app.drydock.intellij.review;

import app.drydock.git.GhCliService;
import app.drydock.git.GitStatusService;
import app.drydock.git.ReviewBase;
import app.drydock.review.ReviewScope;
import app.drydock.review.ReviewScopeRegistry;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Re-resolves a review scope's base branch at review time, not only when the
 * scope was minted.
 *
 * <p>The base resolution ({@code GitStatusService.reviewBase}) runs exactly
 * once per scope -- at mint time, when {@code SessionReviewScopes} builds the
 * scope. The base it records is the local remote-tracking ref {@code
 * origin/<base>}, and nothing in the review tab's reload path ever fetches
 * again: every later diff re-resolves the same ref name against whatever that
 * ref held at mint time. An IDE open for days, or one mint-time fetch that
 * failed (offline, timeout, lock contention), renders the whole upstream
 * history since the last fetch as the branch's work -- an eight-file pull
 * request reviewed as twenty-four hundred files. This class closes that hole:
 * every reload re-runs the scope's base resolution and makes the ref it names
 * fresh before the diff runs.</p>
 *
 * <p>How the base is re-resolved depends on where it came from:</p>
 * <ul>
 *   <li>A scope carrying a PR ref re-reads the PR's declared base ({@code gh
 *       pr view}) and lets {@code GitStatusService}'s throttled single-branch
 *       fetch make {@code origin/<base>} fresh.</li>
 *   <li>A scope without a PR ref whose base was nonetheless declared by a
 *       pull request -- an ordinary branch's local scope, which deliberately
 *       leaves the PR out of its identity -- borrows the PR number from the
 *       registry's PR scope for the same checkout and re-reads it the same
 *       way. With no such sibling (a draft PR gets no PR scope) the branch its
 *       base names is refreshed and the base kept.</li>
 *   <li>Any other scope re-runs the fork heuristic and refreshes the branch
 *       it resolves to.</li>
 * </ul>
 *
 * <p>The rebind is safe by construction: it goes through {@link
 * ReviewScopeRegistry#retargetBase}, which replaces only the base of the
 * registry's <em>live</em> entry -- findings, verdicts and the session
 * binding survive, including a session rebind that landed while the
 * refresh ran. A failed refresh keeps the scope exactly as it was: the tab's
 * header already reports un-fresh provenance through {@code baseNoticeOf},
 * and a guessed base would be worse than a stale labeled one.</p>
 *
 * <p>A reload can fire on every file-save burst, so the refresh is coalesced
 * twice: concurrent calls for one scope id share a single in-flight refresh,
 * and a completed refresh stands for a per-scope TTL. The git fetch is
 * further governed by {@code GitStatusService}'s own throttle (one refresh per
 * repository and branch per five minutes, thirty seconds after a failure).
 * Never blocks the caller; every step runs on the services' own
 * executors.</p>
 */
public final class ReviewBaseRefresher {

    private static final Logger LOG = Logger.getLogger(ReviewBaseRefresher.class.getName());

    private static final String REMOTE_PREFIX = "origin/";

    /**
     * The one PR read the refresh needs. {@link GhCliService} satisfies it in
     * production with {@code gh pr view <n> --json ...,baseRefName,baseRefOid};
     * a seam so tests need no gh.
     */
    public interface PullRequestDetail {
        CompletableFuture<Optional<GhCliService.OpenPullRequest>> of(Path repositoryRoot, int number);
    }

    private final GitStatusService git;
    private final PullRequestDetail pullRequests;
    private final ReviewScopeRegistry registry;
    private final long ttlNanos;
    /** When each scope's last refresh completed; expired entries are dropped on access and on every stamp. */
    private final Map<String, Long> refreshedAt = new ConcurrentHashMap<>();
    /** The one running refresh per scope id, removed when it completes. */
    private final Map<String, CompletableFuture<ReviewScope>> inFlight = new ConcurrentHashMap<>();

    public ReviewBaseRefresher(GitStatusService git, PullRequestDetail pullRequests,
                               ReviewScopeRegistry registry, Duration ttl) {
        this.git = Objects.requireNonNull(git, "git");
        this.pullRequests = Objects.requireNonNull(pullRequests, "pullRequests");
        this.registry = Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        this.ttlNanos = ttl.toNanos();
    }

    /**
     * The scope with a freshly resolved base, rebound in the registry -- or
     * the registry's current copy of the scope when there is nothing to do
     * (the refresh ran inside the TTL window, the PR could not be read, the
     * base did not move) or the refresh failed (the stale-but-labeled base
     * stands). A call while a refresh of the same scope id is running shares
     * that refresh. Never fails, and never throws: a seam that throws
     * synchronously is a failed refresh like any other.
     */
    public CompletableFuture<ReviewScope> refresh(ReviewScope scope) {
        Objects.requireNonNull(scope, "scope");
        String id = scope.id();
        if (fresh(id)) {
            return CompletableFuture.completedFuture(current(scope));
        }
        CompletableFuture<ReviewScope> mine = new CompletableFuture<>();
        CompletableFuture<ReviewScope> running = inFlight.putIfAbsent(id, mine);
        if (running != null) {
            return running.copy();
        }
        // A refresh may have completed between the TTL check and the claim.
        if (fresh(id)) {
            inFlight.remove(id, mine);
            mine.complete(current(scope));
            return mine.copy();
        }
        start(() -> resolve(scope))
                .exceptionally(e -> {
                    LOG.log(Level.WARNING, "The review base of scope " + id + " could not be"
                            + " refreshed; the previously resolved base stands: " + e, e);
                    return current(scope);
                })
                .whenComplete((result, error) -> {
                    // Stamp before releasing the claim: a caller arriving in
                    // between sees either the running refresh or the TTL hit.
                    stamp(id);
                    inFlight.remove(id, mine);
                    mine.complete(error == null && result != null ? result : current(scope));
                });
        return mine.copy();
    }

    /** How many scopes currently hold an unexpired TTL stamp; for tests. */
    int stampedScopes() {
        return refreshedAt.size();
    }

    private boolean fresh(String id) {
        Long at = refreshedAt.get(id);
        if (at == null) {
            return false;
        }
        if (System.nanoTime() - at < ttlNanos) {
            return true;
        }
        refreshedAt.remove(id, at);
        return false;
    }

    private void stamp(String id) {
        long now = System.nanoTime();
        refreshedAt.values().removeIf(at -> now - at >= ttlNanos);
        refreshedAt.put(id, now);
    }

    /** The registry's live copy of {@code scope}, or {@code scope} itself once it is no longer registered. */
    private ReviewScope current(ReviewScope scope) {
        return registry.byId(scope.id()).orElse(scope);
    }

    private CompletableFuture<ReviewScope> resolve(ReviewScope scope) {
        if (scope.baseOrigin().filter(ReviewBase.Origin.PULL_REQUEST_PINNED::equals).isPresent()) {
            // Refreshing via the checkout's default remote could select a different repository's PR.
            // The URL action resolves a new exact snapshot when the user starts another review.
            return CompletableFuture.completedFuture(current(scope));
        }
        Optional<Integer> number = scope.pr().map(ReviewScope.PullRequestRef::number)
                .or(() -> declaredByPullRequest(scope) ? siblingPullRequest(scope) : Optional.<Integer>empty());
        if (number.isPresent()) {
            return start(() -> pullRequests.of(scope.repoRoot(), number.get()))
                    .thenCompose(detail -> detail
                            .map(pr -> rebase(scope, pr))
                            // A PR that no longer reads (closed, gh failing) leaves the
                            // scope alone: its base was chosen with better evidence.
                            .orElseGet(() -> CompletableFuture.completedFuture(current(scope))));
        }
        if (declaredByPullRequest(scope)) {
            // The PR that declared this base is not known here: refresh the
            // branch the base names and keep the declaration.
            return refreshNamedBase(scope.repoRoot(), scope.base()).thenApply(ignored -> current(scope));
        }
        if (scope.kind() != ReviewScope.Kind.WORKTREE && scope.kind() != ReviewScope.Kind.WORKING_TREE) {
            // Only a checkout's local scope had its base chosen by the fork
            // heuristic at mint time; re-running it on anything else could
            // replace a base chosen by other means.
            return CompletableFuture.completedFuture(current(scope));
        }
        Path repositoryRoot = scope.repoRoot();
        return defaultBranch(repositoryRoot)
                .thenCompose(defaultBranch -> start(() -> git.reviewBase(repositoryRoot, scope.diffRoot(),
                        Optional.empty(), Optional.empty(), defaultBranch)))
                .thenCompose(base -> refreshNamedBase(repositoryRoot, base.ref()).thenApply(ignored -> base))
                .thenApply(base -> retarget(scope, base));
    }

    /** Re-resolves {@code scope}'s base from {@code pr}'s declared branch and rebinds it. */
    private CompletableFuture<ReviewScope> rebase(ReviewScope scope, GhCliService.OpenPullRequest pr) {
        Path repositoryRoot = scope.repoRoot();
        Path checkoutRoot = scope.diffRoot();
        Optional<String> baseOid = pr.baseRefOid();
        return defaultBranch(repositoryRoot)
                .thenCompose(defaultBranch -> start(() -> git.reviewBase(repositoryRoot, checkoutRoot,
                        Optional.of(pr.baseRefName()), baseOid, defaultBranch)))
                .thenApply(base -> retarget(scope, base));
    }

    /**
     * Rebinds only the base of the live registry entry; an unchanged base
     * keeps the entry (and notifies nobody), and a scope revoked meanwhile
     * is not resurrected.
     */
    private ReviewScope retarget(ReviewScope scope, ReviewBase base) {
        return registry.retargetBase(scope.id(), base.ref(), Optional.of(base.origin())).orElse(scope);
    }

    /** The repository default as {@code SessionReviewScopes} resolves it at mint time. */
    private CompletableFuture<String> defaultBranch(Path repositoryRoot) {
        return start(() -> git.defaultBranch(repositoryRoot))
                .handle((defaultBranch, failure) -> failure != null || defaultBranch == null
                        || defaultBranch.isEmpty() ? "main" : defaultBranch.get());
    }

    /**
     * Refreshes {@code origin/<branch>} when {@code ref} names one; a bare
     * local branch or a pinned commit has nothing to fetch. Best-effort:
     * completes normally whatever the fetch did.
     */
    private CompletableFuture<Void> refreshNamedBase(Path repositoryRoot, String ref) {
        if (!ref.startsWith(REMOTE_PREFIX)) {
            return CompletableFuture.completedFuture(null);
        }
        String branch = ref.substring(REMOTE_PREFIX.length());
        if (!GitStatusService.isRefComponent(branch)) {
            return CompletableFuture.completedFuture(null);
        }
        return start(() -> git.refreshReviewBaseBranch(repositoryRoot, branch))
                .handle((error, failure) -> {
                    if (failure != null) {
                        LOG.log(Level.WARNING, "Could not refresh review base " + ref + " in "
                                + repositoryRoot + ": " + failure, failure);
                    }
                    return null;
                });
    }

    private static boolean declaredByPullRequest(ReviewScope scope) {
        return scope.baseOrigin().map(ReviewBaseRefresher::isPullRequestOrigin).orElse(false);
    }

    private static boolean isPullRequestOrigin(ReviewBase.Origin origin) {
        return switch (origin) {
            case PULL_REQUEST, PULL_REQUEST_PINNED, PULL_REQUEST_STALE, PULL_REQUEST_PIN_UNREFRESHED,
                    PULL_REQUEST_UNCONFIRMED,
                 PULL_REQUEST_FALLBACK -> true;
            case FORKED_FROM, DEFAULT_UNMEASURED -> false;
        };
    }

    /** The PR number of the registry's PR scope for {@code scope}'s checkout, if there is one. */
    private Optional<Integer> siblingPullRequest(ReviewScope scope) {
        if (scope.worktree().isEmpty()) {
            return Optional.empty();
        }
        Path repositoryRoot = normalized(scope.repoRoot());
        Path checkout = normalized(scope.worktree().get());
        return registry.scopes().stream()
                .filter(other -> other.kind() == ReviewScope.Kind.PR && other.pr().isPresent())
                .filter(other -> normalized(other.repoRoot()).equals(repositoryRoot))
                .filter(other -> other.worktree().map(ReviewBaseRefresher::normalized)
                        .filter(checkout::equals).isPresent())
                .map(other -> other.pr().get().number())
                .findFirst();
    }

    private static Path normalized(Path path) {
        return path.toAbsolutePath().normalize();
    }

    /** {@code step}'s future, or a failed one when {@code step} throws or answers null instead. */
    private static <T> CompletableFuture<T> start(Supplier<CompletableFuture<T>> step) {
        try {
            CompletableFuture<T> future = step.get();
            return future != null ? future
                    : CompletableFuture.failedFuture(new IllegalStateException("no future was returned"));
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}
