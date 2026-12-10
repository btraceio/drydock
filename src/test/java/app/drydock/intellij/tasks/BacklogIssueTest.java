package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.ModelTiers;
import app.drydock.domain.Repository;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.RepositorySettings;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionWorkspace;
import app.drydock.git.GhCliService.OpenIssue;
import app.drydock.git.GhCliService.PullRequestIssueLinks;
import app.drydock.git.JiraIssue;
import app.drydock.intellij.tasks.NewTaskPlan.Inputs;
import app.drydock.intellij.tasks.NewTaskPlan.WorkIn;
import app.drydock.projects.SharedProject;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BacklogIssueTest {
    private static final RepositoryId REPO = RepositoryId.newId();
    private static final Path ROOT = Path.of("/work/repo").toAbsolutePath();
    private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

    @Test
    void githubUsesTriagedIssuesNewestFirstWithNumberAsTieBreaker() {
        var planned = BacklogIssue.github(List.of(github(9, NOW, "triaged"), github(1, NOW, "bug"),
                github(7, NOW, "triaged"), github(2, NOW.minusSeconds(1), "triaged"), github(7, NOW, "triaged")), REPO);
        assertEquals(List.of("#7", "#9", "#2"), planned.stream().map(BacklogIssue::reference).toList());
    }

    @Test
    void jiraKeepsJqlOrderAndSharesIssueIdentityAcrossGroupsButNotHosts() {
        JiraIssue first = jira("PROJ-9", "a.example", "triaged");
        JiraIssue second = jira("PROJ-7", "a.example", "triaged");
        var planned = BacklogIssue.jira(List.of(first, jira("PROJ-8", "a.example", "bug"), second, first), REPO);
        assertEquals(List.of("PROJ-9", "PROJ-7"), planned.stream().map(BacklogIssue::reference).toList());
        assertEquals(planned.getFirst().identity(), BacklogIssue.jira(List.of(first), RepositoryId.newId())
                .getFirst().identity());
        assertNotEquals(planned.getFirst().identity(), BacklogIssue.jira(List.of(jira("PROJ-9", "b.example", "triaged")), REPO)
                .getFirst().identity());
    }

    @Test
    void openPullRequestLinksDoNotConfuseIssueNumbersOrJiraKeyPrefixes() {
        BacklogIssue gh = BacklogIssue.github(List.of(github(7, NOW, "triaged")), REPO).getFirst();
        BacklogIssue jira = BacklogIssue.jira(List.of(jira("PROJ-7", "a.example", "triaged")), REPO).getFirst();
        assertFalse(BacklogIssue.linkedToPullRequest(List.of(new PullRequestIssueLinks("PROJ-70: fix",
                "main", "", List.of("https://github.com/o/other/issues/7")))).test(gh));
        assertFalse(BacklogIssue.linkedToPullRequest(List.of(new PullRequestIssueLinks("PROJ-70: fix",
                "main", "", List.of()))).test(jira));
        assertTrue(BacklogIssue.linkedToPullRequest(List.of(new PullRequestIssueLinks("Fix", "main", "",
                List.of(gh.url().orElseThrow())))).test(gh));
        assertTrue(BacklogIssue.linkedToPullRequest(List.of(new PullRequestIssueLinks("Fix", "feature/proj-7-fix",
                "", List.of()))).test(jira));
        assertTrue(BacklogIssue.linkedToPullRequest(List.of(new PullRequestIssueLinks("Fix", "other-branch",
                "Ticket: <https://a.example/browse/PROJ-7>", List.of()))).test(jira));
    }

    @Test
    void linkedPrMatchingIgnoresNavigationButKeepsHostPathAndFullJiraKey() {
        var jira = BacklogIssue.jira(List.of(jira("MY_PROJ-7", "a.example", "triaged"),
                jira("PROJ-7", "a.example", "triaged")), REPO);
        var gh = BacklogIssue.github(List.of(github(7, NOW, "triaged")), REPO).getFirst();
        var byKey = BacklogIssue.linkedToPullRequest(List.of(new PullRequestIssueLinks("MY_PROJ-7: Fix",
                "main", "", List.of())));
        assertTrue(byKey.test(jira.getFirst()));
        assertFalse(byKey.test(jira.getLast()));
        var byLinks = BacklogIssue.linkedToPullRequest(List.of(new PullRequestIssueLinks("Fix", "main",
                "<https://a.example/browse/MY_PROJ-7?focusedCommentId=17#comment> "
                        + "and <https://github.com/o/r/issues/7#issuecomment-20>", List.of())));
        assertTrue(byLinks.test(jira.getFirst()));
        assertTrue(byLinks.test(gh));
        var different = BacklogIssue.linkedToPullRequest(List.of(new PullRequestIssueLinks("Fix", "main",
                "<https://another.example/browse/MY_PROJ-7?focusedCommentId=17> "
                        + "and <https://a.example/other/browse/MY_PROJ-7#comment>", List.of())));
        assertFalse(different.test(jira.getFirst()));
    }

    @Test
    void rememberedTerminalFallsBackOnlyToAnAvailableCodingAgent() {
        var available = List.of(AgentKind.TERMINAL, AgentKind.CLAUDE, AgentKind.PI);
        assertEquals(Optional.of(AgentKind.CLAUDE), BacklogLauncher.selectCodingAgent(AgentKind.TERMINAL, available));
        assertEquals(Optional.of(AgentKind.PI), BacklogLauncher.selectCodingAgent(AgentKind.PI, available));
        assertTrue(BacklogLauncher.selectCodingAgent(AgentKind.CLAUDE, List.of(AgentKind.TERMINAL)).isEmpty());
    }

    @Test
    void launchUsesFreshWritableWorktreesAndKeepsIssueIdentityAcrossSessionRenames() {
        var issue = BacklogIssue.github(List.of(github(7, NOW, "triaged")), REPO).getFirst();
        SharedProject project = SharedProject.local(REPO, ROOT, "repo", NOW);
        Inputs inputs = new Inputs(project, "repo", Optional.empty(), List.of(), AgentKind.PI, "origin/main",
                List.of("origin/main"), List.of("origin"), Set.of(), Path.of("/worktrees").toAbsolutePath(), "jb", false,
                ignored -> Optional.of("project-model"), ignored -> List.of(), ignored -> ModelTiers.EMPTY,
                ignored -> true, ignored -> false);
        var builtIn = BacklogLauncher.choice(inputs, AgentKind.PI, issue, "");
        var configured = BacklogLauncher.choice(inputs, AgentKind.PI, issue, "Project methodology");
        assertEquals(WorkIn.NEW_WORKTREE, builtIn.workIn());
        assertEquals(SessionMode.WRITES, builtIn.mode());
        assertEquals(AgentKind.PI, builtIn.agent());
        assertEquals(Optional.of("project-model"), builtIn.model());
        assertEquals("origin/main", builtIn.start());
        assertTrue(builtIn.instructions().orElseThrow().contains("Follow a disciplined issue workflow"));
        assertTrue(configured.instructions().orElseThrow().endsWith("Project methodology"));
        assertTrue(configured.instructions().orElseThrow().contains("https://github.com/o/r/issues/7"));
        assertNotEquals(builtIn.folder(), configured.folder());
        var renamed = new ManagedAgentSession.Builder(ManagedSessionId.newId(), REPO, "Renamed by the agent",
                AgentBinding.unlaunched(AgentKind.PI, SessionMode.WRITES),
                SessionWorkspace.inRepository(builtIn.folder()), NOW).build();
        var state = ApplicationState.empty().withSessions(List.of(renamed));
        assertTrue(BacklogIssue.knownSessions(state, ROOT, ignored -> List.of()).test(issue));
        var other = BacklogIssue.github(List.of(github(8, NOW, "triaged")), REPO).getFirst();
        assertFalse(BacklogIssue.knownSessions(state, ROOT, ignored -> List.of()).test(other));
        assertFalse(BacklogIssue.knownSessions(ApplicationState.empty(), ROOT, ignored -> List.of()).test(issue));
        assertTrue(BacklogIssue.linkedToPullRequest(List.of(new PullRequestIssueLinks("Renamed", builtIn.branch(),
                "", List.of()))).test(issue));
    }

    @Test
    void titleMatchesAreCheckoutScopedButMirrorAddressesAreNot() {
        var issue = BacklogIssue.github(List.of(github(7, NOW, "triaged")), REPO).getFirst();
        Path otherRoot = Path.of("/work/other").toAbsolutePath();
        var otherRepo = new Repository(REPO, otherRoot, "other", NOW, NOW, RepositorySettings.DEFAULT);
        var session = new ManagedAgentSession.Builder(ManagedSessionId.newId(), REPO, "#7 Other issue",
                AgentBinding.unlaunched(AgentKind.PI, SessionMode.WRITES),
                SessionWorkspace.inRepository(otherRoot), NOW).build();
        var state = ApplicationState.empty().withRepositories(List.of(otherRepo)).withSessions(List.of(session));
        assertFalse(BacklogIssue.knownSessions(state, ROOT, ignored -> List.of()).test(issue));
        assertTrue(BacklogIssue.knownSessions(state, otherRoot, ignored -> List.of()).test(issue));
        assertTrue(BacklogIssue.knownSessions(state, ROOT, ignored -> List.of(issue.url().orElseThrow() + "#comment"))
                .test(issue));
    }

    @Test
    void theIssuesOwnRepositoryScopesTheOpenPullRequestQuery() {
        var issues = BacklogIssue.github(List.of(github(7, NOW, "triaged"), github(9, NOW, "triaged")), REPO);
        assertEquals(Optional.of("o/r"), BacklogIssue.githubRepository(issues));
        var enterprise = BacklogIssue.github(List.of(new OpenIssue(3, "Issue 3",
                Optional.of("https://GHE.example/team/tool/issues/3"), List.of("triaged"), List.of(),
                Optional.of(NOW))), REPO);
        assertEquals(Optional.of("ghe.example/team/tool"), BacklogIssue.githubRepository(enterprise));
    }

    @Test
    void issuesWithoutOneSharedRepositoryNameNone() {
        var mixed = BacklogIssue.github(List.of(github(7, NOW, "triaged"), new OpenIssue(8, "Issue 8",
                Optional.of("https://github.com/fork/r/issues/8"), List.of("triaged"), List.of(), Optional.of(NOW))),
                REPO);
        assertEquals(Optional.empty(), BacklogIssue.githubRepository(mixed));
        var withoutUrls = BacklogIssue.github(List.of(new OpenIssue(5, "Issue 5", Optional.empty(),
                List.of("triaged"), List.of(), Optional.of(NOW))), REPO);
        assertEquals(Optional.empty(), BacklogIssue.githubRepository(withoutUrls));
    }

    private static OpenIssue github(int number, Instant updated, String label) {
        return new OpenIssue(number, "Issue " + number, Optional.of("https://github.com/o/r/issues/" + number),
                List.of(label), List.of(), Optional.of(updated));
    }

    private static JiraIssue jira(String key, String host, String label) {
        return new JiraIssue(key, key, "https://" + host + "/browse/" + key, List.of(label), Optional.empty());
    }
}
