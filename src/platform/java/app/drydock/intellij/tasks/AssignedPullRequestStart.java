package app.drydock.intellij.tasks;

import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.PullRequestTarget;
import app.drydock.domain.Repository;
import app.drydock.git.GhCliService.BranchPullRequest;
import app.drydock.git.GhCliService.PrInfo.PrLifecycle;
import app.drydock.git.GitStatusService;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

/**
 * The one authorization of a babysitter start on a session's assigned pull
 * request, shared by the tree's Babysit Assigned PR and the MCP start: the
 * session's own repository root (memory-only), the bound on the live
 * by-number read, and the pure refusal over what that read answered. Each
 * caller phrases the refusal's prefix; the reasons are the same sentences.
 *
 * <p>The read runs by number in the session's own repository -- the one
 * the babysitter's worktree checks the head branch out of -- so the answer
 * is accepted only when it is the assignment itself: the same repository
 * and number the target names.</p>
 */
public final class AssignedPullRequestStart {

    /** How long the assigned PR's live by-number read may take. */
    public static final long READ_TIMEOUT_SECONDS = 30;

    /** The refusal reason when the session's repository is gone from the state. */
    public static final String REPOSITORY_GONE = "this session's repository is no longer known to Drydock.";

    private AssignedPullRequestStart() {
    }

    /** Memory-only. The root of {@code session}'s own repository in {@code state}; empty when it is gone. */
    public static Optional<Path> repositoryRootOf(ApplicationState state, ManagedAgentSession session) {
        return state.repositories().stream()
                .filter(repository -> repository.id().equals(session.repositoryId()))
                .findFirst().map(Repository::root);
    }

    /**
     * Pure. Why {@code target} must not be babysat, given the live read in
     * the session's repository ({@code live}); empty when it may. An empty
     * read, a PR that is not the target, a PR that is not OPEN, or a head
     * branch that is not a plain ref name each refuse.
     */
    public static Optional<String> refusal(PullRequestTarget target, Optional<BranchPullRequest> live) {
        if (live.isEmpty()) {
            return Optional.of("it could not be read in this session's repository -- it may belong to another"
                    + " repository, have a fork's head branch, or gh failed.");
        }
        BranchPullRequest pullRequest = live.get();
        if (!isTarget(target, pullRequest)) {
            return Optional.of("it belongs to another repository: PR #" + target.number() + " of this session's"
                    + " repository is " + pullRequest.url().orElse("a PR with no page") + ", not "
                    + target.url() + ".");
        }
        if (pullRequest.state() != PrLifecycle.OPEN) {
            return Optional.of("it is " + pullRequest.state().name().toLowerCase(Locale.ROOT)
                    + " now, not open; there is nothing to babysit.");
        }
        if (!GitStatusService.isRefComponent(pullRequest.headRefName())) {
            return Optional.of("its head branch cannot be used safely in a git refspec.");
        }
        return Optional.empty();
    }

    /**
     * Pure. Whether {@code pullRequest}'s page names {@code target}: the same
     * host, owner and repository (GitHub compares them without case) and the
     * same number. A PR with no page, or a page that is no PR URL, is not
     * the target.
     */
    static boolean isTarget(PullRequestTarget target, BranchPullRequest pullRequest) {
        if (pullRequest.number() != target.number() || pullRequest.url().isEmpty()) {
            return false;
        }
        try {
            PullRequestTarget read = PullRequestTarget.fromUrl(pullRequest.url().get());
            return read.number() == target.number() && read.repository().equalsIgnoreCase(target.repository());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
