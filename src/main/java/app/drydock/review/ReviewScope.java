package app.drydock.review;

import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PullRequestTarget;
import app.drydock.git.DiffScope;
import app.drydock.git.ReviewBase;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * One reviewable thing, addressed by an opaque handle rather than by a
 * session id (Review MCP schema §0).
 *
 * <p>The Review destination is cross-repo, but {@code McpSessionRegistry}
 * binds an MCP caller to exactly <em>one</em> session. A scope handle is
 * therefore the unit an agent addresses: {@link ReviewScopeRegistry} mints
 * it, the human grants it to a session, and every review MCP call carries
 * its {@link #id()}.</p>
 *
 * <p>{@link #worktree()} is empty only for a PR that has not been checked
 * out. That is the whole reason the checkout gate exists: no worktree means
 * no session, which means no agent caller and therefore no reviewer -- the
 * diff can still be read, but nothing can be asked of an agent.</p>
 */
public record ReviewScope(
        String id,
        Kind kind,
        Path repoRoot,
        Optional<Path> worktree,
        String base,
        String head,
        Optional<PullRequestRef> pr,
        Optional<ManagedSessionId> sessionId,
        Optional<ReviewBase.Origin> baseOrigin) {

    /** What is being reviewed; drives the queue icon and how the diff is resolved. */
    public enum Kind {
        /** An agent-authored (or human) checkout under {@code git worktree}. */
        WORKTREE,
        /** Uncommitted changes in a checkout ({@code ❯_}). */
        WORKING_TREE,
        /** A branch against its base, in the main checkout. */
        BRANCH,
        /** A GitHub pull request, checked out or not. */
        PR,
        /** A stack of dependent PRs. */
        STACK
    }

    /** The GitHub side of a {@link Kind#PR} scope. */
    public record PullRequestRef(int number, Optional<String> url) {
        public PullRequestRef {
            if (number <= 0) {
                throw new IllegalArgumentException("PR number must be positive: " + number);
            }
            Objects.requireNonNull(url, "url");
        }
    }

    public ReviewScope {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(repoRoot, "repoRoot");
        Objects.requireNonNull(worktree, "worktree");
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(head, "head");
        Objects.requireNonNull(pr, "pr");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(baseOrigin, "baseOrigin");
        if (id.isBlank()) {
            throw new IllegalArgumentException("scope id must not be blank");
        }
        if (kind == Kind.PR && pr.isEmpty()) {
            throw new IllegalArgumentException("a PR scope must carry a PullRequestRef");
        }
        if (baseOrigin.orElse(null) == ReviewBase.Origin.PULL_REQUEST_PINNED) {
            // The pin is to the URL-selected PR: without that URL its GitHub operations have no target.
            PullRequestTarget pinned = pr.flatMap(PullRequestRef::url).map(PullRequestTarget::fromUrl)
                    .orElseThrow(() -> new IllegalArgumentException("a pinned PR base must carry the PR's URL"));
            if (pinned.number() != pr.get().number()) {
                throw new IllegalArgumentException("a pinned PR base's URL must name PR #" + pr.get().number());
            }
        }
    }

    /** The URL-selected target: GitHub operations must use it instead of inferring the checkout's remote. */
    public Optional<PullRequestTarget> explicitPullRequest() {
        if (baseOrigin.orElse(null) != ReviewBase.Origin.PULL_REQUEST_PINNED) {
            return Optional.empty();
        }
        return pr.flatMap(PullRequestRef::url).map(PullRequestTarget::fromUrl);
    }

    /**
     * The checkout a diff is read from: the worktree when there is one,
     * otherwise the repository's main checkout. A not-checked-out PR
     * therefore still resolves to a directory git can be run in -- what it
     * does not resolve to is a directory containing the PR's code.
     */
    public Path diffRoot() {
        return worktree.orElse(repoRoot);
    }

    /**
     * What this scope's diff covers -- the ONE mapping every reader of a
     * scope's diff goes through (the diff column, the tour, the
     * agent's review tools), so a human and an agent can never be shown
     * different code under the same scope id.
     *
     * <p>A worktree session's "Local changes" is everything the worktree
     * would contribute: its branch commits and its uncommitted work, from
     * the fork point ({@link DiffScope#BRANCH_WORKING_TREE}). It used to be
     * {@code base...HEAD}, which silently left out every edit not yet
     * committed under a chip promising local changes.</p>
     */
    public DiffScope diffScope() {
        return switch (kind) {
            case WORKING_TREE -> DiffScope.WORKING_TREE;
            case WORKTREE -> DiffScope.BRANCH_WORKING_TREE;
            case BRANCH, PR, STACK -> DiffScope.BASE;
        };
    }

    /**
     * Whether a diff may be run for this scope at all.
     *
     * <p>False for a pull request with no checkout. {@link #diffRoot()} falls
     * back to the repository's main checkout there, so the only diff
     * obtainable would be that checkout's HEAD against the PR's base -- a
     * real diff of the wrong thing, which is the most misleading kind. Such a
     * scope is read through the checkout gate or the patch-only path, or not
     * at all.</p>
     */
    public boolean diffable() {
        return worktree.isPresent();
    }

    /** This scope with {@code session} bound (the checkout gate's result, M5). */
    public ReviewScope withSession(ManagedSessionId session) {
        return new ReviewScope(id, kind, repoRoot, worktree, base, head, pr,
                Optional.ofNullable(session), baseOrigin);
    }

    /** This scope with {@code newWorktree} as its checkout. */
    public ReviewScope withWorktree(Path newWorktree) {
        return new ReviewScope(id, kind, repoRoot, Optional.ofNullable(newWorktree), base, head, pr,
                sessionId, baseOrigin);
    }
}
