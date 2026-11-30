package app.drydock.intellij.tasks;

import app.drydock.git.GhCliService;
import app.drydock.git.GhCliService.IssueListing;
import app.drydock.git.JiraIssueListing;
import app.drydock.projects.SharedProject;
import app.drydock.tasks.BatchTriagePlan;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/** Fresh, bounded tracker reads; never use the tree's search results or caches as a queue. */
final class BacklogSources {
    private static final long TIMEOUT_SECONDS = 40;

    record Snapshot(List<BacklogIssue> issues, Predicate<BacklogIssue> linkedToPr, Optional<String> warning) { }

    private BacklogSources() { }

    static Snapshot load(SharedProject repo, Path mainRoot, JiraGroup group)
            throws InterruptedException, ExecutionException, TimeoutException {
        GitHubProjectSettings githubSettings = GitHubProjectSettings.load(repo.id());
        try (GhCliService github = new GhCliService()) {
            List<BacklogIssue> issues = group == null ? githubIssues(repo, mainRoot, githubSettings, github)
                    : jiraIssues(repo, mainRoot, group);
            if (issues.isEmpty()) return new Snapshot(issues, ignored -> false, Optional.empty());
            Optional<String> repository = githubSettings.repository();
            if (group == null && repository.isEmpty()) {
                // Unconfigured, gh would resolve the PR query from the checkout's default remote -- a
                // fork in a forked checkout. Ask the repository the listed issues actually belong to.
                repository = Optional.of(BacklogIssue.githubRepository(issues).orElseThrow(
                        () -> new IllegalStateException("Could not tell which GitHub repository the issues belong"
                                + " to; set the repository in this project's GitHub settings")));
            }
            try {
                var links = github.openPullRequestIssueLinks(mainRoot, repository)
                        .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return new Snapshot(issues, BacklogIssue.linkedToPullRequest(links), Optional.empty());
            } catch (ExecutionException | TimeoutException e) {
                // A Jira group need not have a GitHub repository. Only that optional auto-detection
                // may proceed without PR evidence, and the confirmation must say what could not be checked.
                if (group == null || githubSettings.repository().isPresent()) throw e;
                return new Snapshot(issues, ignored -> false,
                        Optional.of("Open GitHub pull requests could not be checked for linked issues."));
            }
        }
    }

    private static List<BacklogIssue> githubIssues(SharedProject repo, Path mainRoot, GitHubProjectSettings settings,
                                                   GhCliService github)
            throws InterruptedException, ExecutionException, TimeoutException {
        if (!settings.issuesEnabled()) throw new IllegalStateException("GitHub issues are disabled for this project");
        String search = "label:" + BatchTriagePlan.TRIAGED_LABEL + " sort:updated-desc";
        return switch (github.searchIssues(mainRoot, settings.repository(), search).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            case IssueListing.Listed listed -> BacklogIssue.github(listed.issues(), repo.id());
            case IssueListing.Failed failed -> throw new IllegalStateException(failed.message());
            case IssueListing.Unsupported ignored -> throw new IllegalStateException("GitHub issues are unavailable");
        };
    }

    private static List<BacklogIssue> jiraIssues(SharedProject repo, Path mainRoot, JiraGroup group)
            throws InterruptedException, ExecutionException, TimeoutException {
        JiraProjectSettings settings = JiraProjectSettings.load(repo.id());
        try (JiraIssueSource source = new JiraIssueSource()) {
            return switch (source.issuesOf(mainRoot, settings, group).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                case JiraIssueListing.Listed listed -> BacklogIssue.jira(listed.issues(), repo.id());
                case JiraIssueListing.Failed failed -> throw new IllegalStateException(failed.message());
                case JiraIssueListing.Unsupported ignored -> throw new IllegalStateException("Jira is not configured");
            };
        }
    }
}
