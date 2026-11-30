package app.drydock.intellij.tasks;

import app.drydock.domain.ApplicationState;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionMode;
import app.drydock.git.GhCliService.OpenIssue;
import app.drydock.git.GhCliService.PullRequestIssueLinks;
import app.drydock.git.JiraIssue;
import app.drydock.sdlc.WorkflowBundle;
import app.drydock.tasks.BatchTriagePlan;
import app.drydock.tasks.TaskMirror;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

record BacklogIssue(String identity, String reference, Optional<String> url, boolean jira, NewTaskPreset preset) {
    private static final Pattern MARKER = Pattern.compile("(?:^|[-/])backlog-([a-f0-9]{24})-[a-f0-9]{32}$");
    private static final Pattern JIRA_KEY = Pattern.compile("(?i)(?<![a-z0-9_])[a-z][a-z0-9_]*-[0-9]+(?![a-z0-9])");
    private static final Pattern LINK = Pattern.compile("https?://[^\\s<>()\\[\\]\\\"']+");

    static List<BacklogIssue> github(List<OpenIssue> issues, RepositoryId repository) {
        Set<String> seen = new HashSet<>();
        return issues.stream().filter(issue -> triaged(issue.labels()))
                .sorted(Comparator.comparing((OpenIssue issue) -> issue.updatedAt().orElse(Instant.EPOCH))
                        .reversed().thenComparingInt(OpenIssue::number))
                .map(issue -> of("#" + issue.number(), issue.url(), false, repository, NewTaskPreset.implement(issue)))
                .filter(issue -> seen.add(issue.identity())).toList();
    }

    static List<BacklogIssue> jira(List<JiraIssue> issues, RepositoryId repository) {
        Set<String> seen = new HashSet<>();
        return issues.stream().filter(issue -> triaged(issue.labels()))
                .map(issue -> of(issue.key(), Optional.of(issue.url()), true, repository, NewTaskPreset.implement(issue)))
                .filter(issue -> seen.add(issue.identity())).toList();
    }

    private static boolean triaged(List<String> labels) {
        return labels.contains(BatchTriagePlan.TRIAGED_LABEL);
    }

    private static BacklogIssue of(String ref, Optional<String> url, boolean jira, RepositoryId repo,
                                   NewTaskPreset preset) {
        Optional<String> canonical = url.filter(value -> !value.isBlank()).map(BacklogIssue::normalizeAddress);
        String address = canonical.orElse(repo + ":" + ref);
        return new BacklogIssue(WorkflowBundle.sha256Hex(address.getBytes(StandardCharsets.UTF_8)).substring(0, 24),
                ref, canonical, jira, preset);
    }

    String branch(String attribution) {
        // The directory slug records the same identity as the branch. A session remains identifiable
        // after renaming it or restarting the IDE, without adding a new session-state wire field.
        return TaskBranchNames.prefixed("backlog-" + identity + "-" + UUID.randomUUID().toString().replace("-", ""),
                attribution);
    }

    static Predicate<BacklogIssue> knownSessions(ApplicationState state, Path mainRoot,
                                                 Function<String, List<String>> mirrorsOfSession) {
        Set<RepositoryId> repositories = new HashSet<>();
        state.repositories().stream().filter(repo -> repo.root().equals(mainRoot))
                .forEach(repo -> repositories.add(repo.id()));
        Set<String> markers = new HashSet<>();
        Set<String> references = new HashSet<>();
        Set<String> urls = new HashSet<>();
        state.sessions().stream().filter(session -> session.mode() == SessionMode.WRITES).forEach(session -> {
            mirrorsOfSession.apply(session.id().toString()).stream().map(BacklogIssue::normalizeAddress).forEach(urls::add);
            Path folder = session.workingDirectory().getFileName();
            if (folder != null) marker(folder.toString()).ifPresent(markers::add);
            // Existing single-issue Implement sessions have no structured issue identity.
            // Their unchanged preset title is a signal only within the checkout that owns them.
            if (repositories.contains(session.repositoryId())) {
                references.add(session.displayName().split("\\s+", 2)[0]);
            }
        });
        return issue -> markers.contains(issue.identity()) || references.contains(issue.reference())
                || issue.url().filter(urls::contains).isPresent();
    }

    static Predicate<BacklogIssue> linkedToPullRequest(List<PullRequestIssueLinks> pullRequests) {
        Set<String> markers = new HashSet<>();
        Set<String> urls = new HashSet<>();
        Set<String> jiraKeys = new HashSet<>();
        for (PullRequestIssueLinks pr : pullRequests) {
            marker(pr.branch()).ifPresent(markers::add);
            pr.closingIssues().stream().map(BacklogIssue::normalizeAddress).forEach(urls::add);
            LINK.matcher(pr.body()).results()
                    .map(match -> match.group().replaceFirst("[.,;:]+$", ""))
                    .map(BacklogIssue::normalizeAddress).forEach(urls::add);
            JIRA_KEY.matcher(pr.branch() + " " + pr.title()).results()
                    .map(match -> match.group().toUpperCase(Locale.ROOT)).forEach(jiraKeys::add);
        }
        return issue -> markers.contains(issue.identity()) || issue.url().filter(urls::contains).isPresent()
                || issue.jira() && jiraKeys.contains(issue.reference().toUpperCase(Locale.ROOT));
    }

    /**
     * The one GitHub repository ({@code OWNER/REPO}, or {@code HOST/OWNER/REPO}
     * off github.com) the GitHub issues' pages live in; empty when no issue
     * carries a parsable issue URL or the issues span several repositories.
     */
    static Optional<String> githubRepository(List<BacklogIssue> issues) {
        Set<String> repositories = new HashSet<>();
        for (BacklogIssue issue : issues) {
            if (!issue.jira()) issue.url().flatMap(BacklogIssue::issueRepository).ifPresent(repositories::add);
        }
        return repositories.size() == 1 ? repositories.stream().findFirst() : Optional.empty();
    }

    private static Optional<String> issueRepository(String address) {
        URI uri;
        try {
            uri = URI.create(address);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        String host = uri.getHost();
        String path = uri.getPath();
        if (host == null || path == null) return Optional.empty();
        String[] segments = path.replaceFirst("^/", "").split("/");
        if (segments.length < 4 || segments[0].isEmpty() || segments[1].isEmpty() || !"issues".equals(segments[2])) {
            return Optional.empty();
        }
        String repository = segments[0] + "/" + segments[1];
        return Optional.of(host.equalsIgnoreCase("github.com") ? repository
                : host.toLowerCase(Locale.ROOT) + "/" + repository);
    }

    /** Match the issue page, not the selected tab or comment within it. */
    private static String normalizeAddress(String address) {
        int query = address.indexOf('?');
        int fragment = address.indexOf('#');
        int end = Math.min(query < 0 ? address.length() : query, fragment < 0 ? address.length() : fragment);
        return TaskMirror.normalize(address.substring(0, end));
    }

    private static Optional<String> marker(String text) {
        var match = MARKER.matcher(text);
        return match.find() ? Optional.of(match.group(1)) : Optional.empty();
    }
}
