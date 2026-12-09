package app.drydock.intellij.tasks;

import app.drydock.domain.PullRequestTarget;
import app.drydock.domain.RepositoryId;
import app.drydock.git.PrCheckoutService;
import app.drydock.git.PrReviewCheckout;
import app.drydock.git.WorktreeNaming;
import app.drydock.intellij.projects.SharedProjectsService;
import app.drydock.projects.SharedProject;

import com.intellij.openapi.progress.ProcessCanceledException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * The registration, repository-mapping and checkout-location policy of a review started from a
 * pasted PR URL, shared by the URL action (discovery) and both launch paths (revalidation of the
 * selected registration). Dialogs and progress stay with the caller. Blocking: never on the EDT.
 */
final class UrlReviewPreparation {

    /** A registered checkout whose repository could not be read, kept apart from confirmed nonmatches. */
    record Uninspectable(SharedProject project, String reason) {
        Uninspectable {
            Objects.requireNonNull(project, "project");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** The registered projects mapped to the URL's repository, and those that could not be inspected. */
    record Discovery(List<SharedProject> matches, List<Uninspectable> uninspectable) {
        Discovery {
            matches = List.copyOf(matches);
            uninspectable = List.copyOf(uninspectable);
        }
    }

    private final SharedProjectsService projects;
    private final PrReviewCheckout git;
    private final Function<RepositoryId, Optional<String>> configured;

    UrlReviewPreparation(SharedProjectsService projects, PrReviewCheckout git) {
        this(projects, git, id -> GitHubProjectSettings.load(id).repository());
    }

    UrlReviewPreparation(SharedProjectsService projects, PrReviewCheckout git,
                         Function<RepositoryId, Optional<String>> configured) {
        this.projects = Objects.requireNonNull(projects, "projects");
        this.git = Objects.requireNonNull(git, "git");
        this.configured = Objects.requireNonNull(configured, "configured");
    }

    /** Every registered local project mapped to {@code target}; one unreadable checkout does not hide the rest. */
    Discovery discover(PullRequestTarget target, Runnable checkCanceled) {
        return discover(projects.projects(), target, project -> configured.apply(project.id()),
                project -> git.originRepository(project.root()), checkCanceled);
    }

    /**
     * Discovery over the two repository sources (pure but for the probes): a probe failure is
     * recorded against its registration and discovery continues; cancellation and interruption
     * still end it.
     */
    static Discovery discover(List<SharedProject> candidates, PullRequestTarget target,
                              Function<SharedProject, Optional<String>> configured,
                              Function<SharedProject, Optional<String>> origin, Runnable checkCanceled) {
        List<SharedProject> matches = new ArrayList<>();
        List<Uninspectable> uninspectable = new ArrayList<>();
        for (SharedProject project : candidates) {
            if (project.isRemote()) {
                continue;
            }
            checkCanceled.run();
            boolean matched;
            try {
                matched = matches(project, target, configured, origin);
            } catch (ProcessCanceledException e) {
                throw e;
            } catch (RuntimeException e) {
                if (Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                uninspectable.add(new Uninspectable(project,
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                continue;
            }
            if (matched) {
                matches.add(project);
            }
        }
        return new Discovery(matches, uninspectable);
    }

    /** An explicit GitHub setting decides; otherwise the checkout's origin does. Throws when a probe fails. */
    static boolean matches(SharedProject project, PullRequestTarget target,
                           Function<SharedProject, Optional<String>> configured,
                           Function<SharedProject, Optional<String>> origin) {
        return !project.isRemote() && configured.apply(project).map(UrlReviewPreparation::qualify)
                .or(() -> origin.apply(project)).filter(target.repository()::equalsIgnoreCase).isPresent();
    }

    private static String qualify(String repository) {
        return repository.indexOf('/') == repository.lastIndexOf('/') ? "github.com/" + repository : repository;
    }

    /** The selected registration as it stands now: still local here, at the same root. */
    SharedProject requireRegistered(RepositoryId id, Path root, String displayName) {
        return projects.byIdNow(id).filter(current -> !current.isRemote() && current.root().equals(root))
                .orElseThrow(() -> new IllegalStateException(displayName + " is no longer registered here."));
    }

    /** Strict final validation of the selected registration: registered, and still mapped to {@code target}. */
    SharedProject revalidate(RepositoryId id, Path root, String displayName, PullRequestTarget target) {
        SharedProject current = requireRegistered(id, root, displayName);
        if (!matches(current, target, project -> configured.apply(project.id()),
                project -> git.originRepository(project.root()))) {
            throw new IllegalStateException(current.displayName() + " no longer matches " + target.repository() + ".");
        }
        return current;
    }

    /**
     * Where the PR is reviewed for {@code project}: the worktree its own checkout already has on
     * the PR branch, otherwise a new directory named for this registration.
     */
    Path worktreeFor(SharedProject project, PullRequestTarget target, Path home, Optional<Path> worktreesDirectory) {
        String branch = PrCheckoutService.localBranchFor(target.number());
        return git.worktreeOnBranch(project.root(), branch)
                .orElseGet(() -> newWorktreeDirectory(home, worktreesDirectory, project, branch))
                .toAbsolutePath().normalize();
    }

    /** Includes the registration's stable id, so two registered clones of one repository never share it. */
    static Path newWorktreeDirectory(Path home, Optional<Path> worktreesDirectory, SharedProject project,
                                     String branch) {
        String id = project.id().value().toString().replace("-", "").substring(0, 8);
        return WorktreeNaming.defaultDirectory(home, worktreesDirectory, project.displayName() + "-" + id, branch);
    }

    /** A cancellation that arrived once the checkout existed keeps it, and says where. */
    static String keptAfterCancel(int number, Path worktree) {
        return "The review of PR #" + number + " was cancelled after its checkout was created. The checkout was "
                + "kept at " + worktree + "; use Review PR by URL again to review it.";
    }
}
