package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitState;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionActivity;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SessionWorkspace;
import app.drydock.domain.SshRemote;
import app.drydock.git.BranchCatalog;
import app.drydock.git.BranchRef;
import app.drydock.git.GhCliService.BranchPullRequest;
import app.drydock.git.GhCliService.CiFailure;
import app.drydock.git.GhCliService.IssueListing;
import app.drydock.git.GhCliService.OpenIssue;
import app.drydock.git.GhCliService.OpenPullRequest;
import app.drydock.git.GhCliService.PrInfo.PrLifecycle;
import app.drydock.git.GhCliService.PullRequestListing;
import app.drydock.git.JiraIssue;
import app.drydock.git.JiraIssueListing;
import app.drydock.git.WorktreeService.Worktree;
import app.drydock.intellij.tasks.TaskNode.AddCurrentProject;
import app.drydock.intellij.tasks.TaskNode.AllPullRequestsRow;
import app.drydock.intellij.tasks.TaskNode.BranchRow;
import app.drydock.intellij.tasks.TaskNode.Ghost;
import app.drydock.intellij.tasks.TaskNode.GhostSource;
import app.drydock.intellij.tasks.TaskNode.GitHubNode;
import app.drydock.intellij.tasks.TaskNode.IdleWorktree;
import app.drydock.intellij.tasks.TaskNode.IssueRow;
import app.drydock.intellij.tasks.TaskNode.JiraGroupRow;
import app.drydock.intellij.tasks.TaskNode.JiraIssueRow;
import app.drydock.intellij.tasks.TaskNode.JiraNode;
import app.drydock.intellij.tasks.TaskNode.PrGroupRow;
import app.drydock.intellij.tasks.TaskNode.ProjectRow;
import app.drydock.intellij.tasks.TaskNode.PullRequestRow;
import app.drydock.intellij.tasks.TaskNode.Section;
import app.drydock.intellij.tasks.TaskNode.SectionKind;
import app.drydock.intellij.tasks.TaskNode.StaleWorktrees;
import app.drydock.intellij.tasks.TaskNode.TaskRow;
import app.drydock.intellij.tasks.TaskNode.WorktreeGroup;
import app.drydock.projects.SharedProject;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskTreeModelTest {

    private static final Instant T = Instant.parse("2026-10-19T10:00:00Z");

    private static final Path DRYDOCK = Path.of("/w/drydock").toAbsolutePath();
    private static final Path BTRACE = Path.of("/w/btrace").toAbsolutePath();
    private static final Path ALPHA = Path.of("/w/alpha").toAbsolutePath();

    /** Fluent inputs: every path given here is already canonical, as gather() makes them. */
    private static final class In {
        final List<SharedProject> projects = new ArrayList<>();
        final List<ManagedAgentSession> sessions = new ArrayList<>();
        final Map<Path, List<Worktree>> worktrees = new HashMap<>();
        final Map<Path, Path> mainRootOf = new HashMap<>();
        Optional<Path> currentMain = Optional.empty();
        Optional<Path> currentWorking = Optional.empty();
        final Map<ManagedSessionId, Optional<SessionActivity>> activity = new HashMap<>();
        final Set<ManagedSessionId> running = new HashSet<>();
        final Map<ManagedSessionId, TaskTreeModel.Host> hosts = new HashMap<>();
        final Set<Path> missing = new HashSet<>();
        final Map<RepositoryId, Path> recordedRoots = new HashMap<>();
        final Set<Path> worktreeContainers = new HashSet<>();
        final Set<Path> pullRequestContainers = new HashSet<>();
        final Set<Path> githubIssueRoots = new HashSet<>();
        final Set<Path> githubGhostRoots = new HashSet<>();
        final Set<Path> jiraRoots = new HashSet<>();
        final Set<Path> jiraGhostRoots = new HashSet<>();
        final Set<Path> openFolders = new HashSet<>();
        final Map<Path, Instant> lastActivity = new HashMap<>();
        final Map<Path, IssueListing> issues = new HashMap<>();
        final Map<Path, List<JiraGroups.Listing>> jiraGroups = new HashMap<>();
        final Map<Path, PullRequestListing> pullRequests = new HashMap<>();
        final Map<Path, List<Worktree>> pullRequestDedupWorktrees = new HashMap<>();
        final Map<Path, BranchCatalog> branches = new HashMap<>();
        Map<ManagedSessionId, Boolean> resumable = Map.of();
        final Map<ManagedSessionId, BranchPullRequest> pullRequestsBySession = new HashMap<>();
        Optional<String> problem = Optional.empty();
        String filter = "";
        final Set<Path> pendingIssueRoots = new HashSet<>();
        final Set<ListingExpansionTracker.GroupKey> pendingJiraGroups = new HashSet<>();
        final Map<ManagedSessionId, SessionBabysit> babysit = new HashMap<>();
        final Map<Path, List<PrGroups.Listing>> prGroups = new HashMap<>();
        final Set<Path> pendingAllPullRequests = new HashSet<>();
        final Set<ListingExpansionTracker.GroupKey> pendingPrGroups = new HashSet<>();
        final List<String> prTerms = new ArrayList<>();
        /** The roots whose Worktrees section was opened; null: every listed root, the gather's old shape. */
        Set<Path> worktreeSections;

        In project(Path root) {
            projects.add(SharedProject.local(RepositoryId.newId(), root, root.getFileName().toString(), T));
            worktrees.computeIfAbsent(root, r -> new ArrayList<>()).add(main(root, "main"));
            worktreeContainers.add(root);
            mainRootOf.put(root, root);
            // The gather serves a branch listing with the worktree one; the
            // default is the served-but-empty shape (the section stays out),
            // and a test that wants the loading state removes the entry.
            branches.put(root, new BranchCatalog(List.of(), List.of()));
            return this;
        }

        /** The project's merged branch catalog, as the gather serves it for an opened Branches section. */
        In catalog(Path root, BranchRef... refs) {
            branches.put(root, new BranchCatalog(List.of(refs), List.of("origin")));
            return this;
        }

        /** The catalog for the single project; the tests' one-project shape. */
        In catalog(BranchRef... refs) {
            return catalog(projects.get(0).root(), refs);
        }

        /** GitHub issues enabled with a configured repository: the real, lazy node. */
        In githubIssues(Path root) {
            githubIssueRoots.add(root);
            return this;
        }

        /** GitHub issues enabled but with nothing to auto-detect from: the ghost. */
        In githubGhost(Path root) {
            githubGhostRoots.add(root);
            return this;
        }

        /** The Jira connection enabled: the Jira node with its group definitions. */
        In jira(Path root) {
            jiraRoots.add(root);
            return this;
        }

        /** The Jira connection disabled: the ghost. */
        In jiraGhost(Path root) {
            jiraGhostRoots.add(root);
            return this;
        }

        In worktree(Path main, Path dir, String branch) {
            worktrees.computeIfAbsent(main, r -> new ArrayList<>()).add(linked(dir, branch));
            mainRootOf.put(dir, main);
            return this;
        }

        In current(Path main, Path working) {
            currentMain = Optional.of(main);
            currentWorking = Optional.of(working);
            return this;
        }

        TaskTreeModel.Inputs build() {
            return new TaskTreeModel.Inputs(projects, sessions, worktrees, mainRootOf, currentMain, currentWorking,
                    activity, running, hosts, missing, recordedRoots, worktreeContainers,
                    pullRequestContainers, githubIssueRoots, githubGhostRoots, jiraRoots, jiraGhostRoots,
                    openFolders, lastActivity, T,
                    issues, jiraGroups, pullRequests, pullRequestDedupWorktrees, problem, filter,
                    prTerms, List.of(), Optional.empty(),
                    resumable, pullRequestsBySession, Map.of(), Map.of(),
                    pendingIssueRoots, pendingJiraGroups, babysit, branches,
                    prGroups, pendingAllPullRequests, pendingPrGroups,
                    worktreeSections == null ? worktrees.keySet() : worktreeSections);
        }
    }

    private static Worktree main(Path path, String branch) {
        return new Worktree(path, Optional.of(branch), true, false, false, false, Optional.empty(), false);
    }

    private static Worktree linked(Path path, String branch) {
        return new Worktree(path, Optional.of(branch), false, false, false, false, Optional.empty(), false);
    }

    private static ManagedAgentSession session(String name, Path workingDirectory, AgentKind kind, Instant opened) {
        return new ManagedAgentSession.Builder(ManagedSessionId.newId(), RepositoryId.newId(), name,
                AgentBinding.unlaunched(kind, SessionMode.WRITES), SessionWorkspace.inRepository(workingDirectory), T)
                .status(SessionStatus.INACTIVE)
                .lastOpenedAt(opened)
                .build();
    }

    private static ManagedAgentSession session(String name, Path workingDirectory) {
        return session(name, workingDirectory, AgentKind.CLAUDE, T);
    }

    private static ProjectRow projectRow(List<TaskNode> nodes, Path root) {
        return nodes.stream().filter(ProjectRow.class::isInstance).map(ProjectRow.class::cast)
                .filter(row -> row.project().root().equals(root)).findFirst().orElseThrow();
    }

    private static List<Path> projectRoots(List<TaskNode> nodes) {
        return nodes.stream().filter(ProjectRow.class::isInstance).map(node -> ((ProjectRow) node).project().root())
                .toList();
    }

    private static Optional<Section> section(ProjectRow row, SectionKind kind) {
        return row.children().stream().filter(Section.class::isInstance).map(Section.class::cast)
                .filter(section -> section.kind() == kind).findFirst();
    }

    /** Session entities, flattening the optional Active/Inactive presentation folders. */
    private static List<TaskNode> sessionNodes(ProjectRow row) {
        List<TaskNode> children = section(row, SectionKind.SESSIONS).orElseThrow().children();
        if (children.stream().allMatch(Section.class::isInstance)) {
            return children.stream().map(Section.class::cast).flatMap(group -> group.children().stream()).toList();
        }
        return children;
    }

    private static List<TaskNode> worktreeNodes(ProjectRow row) {
        return section(row, SectionKind.WORKTREES).orElseThrow().children();
    }

    private static List<TaskNode> issueNodes(ProjectRow row) {
        return section(row, SectionKind.ISSUES).orElseThrow().children();
    }

    private static GitHubNode githubNode(ProjectRow row) {
        return issueNodes(row).stream().filter(GitHubNode.class::isInstance).map(GitHubNode.class::cast)
                .findFirst().orElseThrow();
    }

    private static JiraNode jiraNode(ProjectRow row) {
        return issueNodes(row).stream().filter(JiraNode.class::isInstance).map(JiraNode.class::cast)
                .findFirst().orElseThrow();
    }

    private static List<TaskNode> pullRequestNodes(ProjectRow row) {
        return section(row, SectionKind.PULL_REQUESTS).orElseThrow().children();
    }

    private static OpenPullRequest pullRequest(int number, String title, String headBranch, boolean draft) {
        return new OpenPullRequest(number, title, headBranch, "main", draft, Optional.empty(), Optional.empty());
    }

    private static JiraIssue jiraIssue(String key, String summary, List<String> labels, Optional<Instant> updatedAt) {
        return new JiraIssue(key, summary, "https://acme.atlassian.net/browse/" + key, labels, updatedAt);
    }

    /** One fetched group: rows in Jira's own returned order, the id derived from the name. */
    private static JiraGroups.Listing listedGroup(String name, List<JiraIssue> issues) {
        return new JiraGroups.Listing(new JiraGroup("g-" + name.toLowerCase(Locale.ROOT), name,
                "project = DRY ORDER BY updated DESC"), Optional.of(new JiraIssueListing.Listed(issues)));
    }

    /** "#9" for a GitHub row, the key for a Jira row: one section's rows as comparable ids. */
    private static String issueRowId(TaskNode node) {
        if (node instanceof IssueRow issue) {
            return "#" + issue.issue().number();
        }
        if (node instanceof JiraIssueRow jira) {
            return jira.issue().key();
        }
        throw new AssertionError("unexpected issue row: " + node);
    }

    /** A section's GitHub rows: the rows inside its GitHub node. */
    private static List<String> githubRowIds(ProjectRow row) {
        return githubNode(row).children().stream().map(TaskTreeModelTest::issueRowId).toList();
    }

    /** A section's Jira rows: the rows inside the named group of its Jira node. */
    private static List<String> jiraRowIds(ProjectRow row, String groupName) {
        return jiraNode(row).children().stream()
                .filter(JiraGroupRow.class::isInstance).map(JiraGroupRow.class::cast)
                .filter(group -> group.group().name().equals(groupName)).findFirst().orElseThrow()
                .children().stream().map(TaskTreeModelTest::issueRowId).toList();
    }

    @Test
    void aListProblemIsTheFirstRow() {
        In in = new In().project(ALPHA);
        in.problem = Optional.of("projects.json is malformed; fix it to change projects.");

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        assertEquals(new TaskNode.ListProblem("projects.json is malformed; fix it to change projects."), nodes.get(0));
        assertEquals(List.of(ALPHA), projectRoots(nodes));
    }

    @Test
    void currentProjectFirstThenAlphabetical() {
        In in = new In().project(DRYDOCK).project(BTRACE).project(ALPHA).current(DRYDOCK, DRYDOCK);

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        assertEquals(List.of(DRYDOCK, ALPHA, BTRACE), projectRoots(nodes));
        assertTrue(projectRow(nodes, DRYDOCK).isThisWindow());
    }

    @Test
    void unregisteredCurrentProjectGetsAddRowWithItsRunningTasks() {
        In in = new In().project(ALPHA).current(BTRACE, BTRACE);
        in.mainRootOf.put(BTRACE, BTRACE);
        ManagedAgentSession here = session("Fix probe leak", BTRACE);
        in.sessions.add(here);
        in.running.add(here.id());

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        assertEquals(new AddCurrentProject(BTRACE, "btrace"), nodes.get(0));
        TaskRow row = assertInstanceOf(TaskRow.class, nodes.get(1));
        assertEquals(here.id(), row.session().id());
        assertEquals(List.of(ALPHA), projectRoots(nodes));
    }

    @Test
    void remoteProjectsShowLikeLocalOnesWithTheirSessions() {
        In in = new In().project(ALPHA);
        SshRemote remote = new SshRemote("box", "/srv/r");
        in.projects.add(new SharedProject(RepositoryId.newId(), remote.placeholderRoot(), "r", T, Optional.of(remote)));
        // A session in the remote repository: its working directory is the
        // same placeholder root the project row stores.
        SharedProject registered = in.projects.get(1);
        in.sessions.add(session("Remote session", registered.root()));

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        // Both rows show; the remote one is not a missing folder and its
        // session places under it (the placeholder is the session's own
        // working directory, so no local git knowledge is needed).
        assertEquals(Set.of(ALPHA, registered.root()),
                Set.copyOf(projectRoots(nodes)));
    }

    @Test
    void singleTaskWorktreeIsFlatRowWithBranch() {
        Path wt = Path.of("/wt/drydock-task-centric").toAbsolutePath();
        In in = new In().project(DRYDOCK).worktree(DRYDOCK, wt, "task-centric");
        in.sessions.add(session("Task-centric tool window", wt));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), DRYDOCK);

        TaskRow task = assertInstanceOf(TaskRow.class, sessionNodes(row).get(0));
        assertEquals(Optional.of("task-centric"), task.branch());
        assertEquals(1, sessionNodes(row).size());
        assertTrue(section(row, SectionKind.WORKTREES).isEmpty(),
                "a worktree with a session must not also appear under Worktrees");
    }

    @Test
    void aSessionInASubdirectoryOfAWorktreeShowsThatWorktreesBranch() {
        // The linked worktree sits UNDER the main checkout root so
        // placement()'s deepest-prefix fallback resolves the session's main
        // checkout; the row's branch is then the deepest listed worktree
        // containing the session's directory.
        Path wt = DRYDOCK.resolve(".wt/fix");
        In in = new In().project(DRYDOCK).worktree(DRYDOCK, wt, "task-centric");
        in.sessions.add(session("Nested session", wt.resolve("nested/dir")));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), DRYDOCK);

        TaskRow task = assertInstanceOf(TaskRow.class, sessionNodes(row).get(0));
        assertEquals(Optional.of("task-centric"), task.branch(),
                "the linked worktree is the deepest prefix ancestor: its branch wins");
    }

    @Test
    void aSessionInASubdirectoryOfTheMainCheckoutShowsTheMainBranch() {
        In in = new In().project(DRYDOCK);
        in.sessions.add(session("Nested session", DRYDOCK.resolve("src/x")));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), DRYDOCK);

        TaskRow task = assertInstanceOf(TaskRow.class, sessionNodes(row).get(0));
        assertEquals(Optional.of("main"), task.branch(),
                "a session in a subdirectory of the main checkout still badges its branch");
    }

    @Test
    void twoTasksInOneWorktreeBecomeGroup() {
        Path wt = Path.of("/wt/btrace-jfr").toAbsolutePath();
        In in = new In().project(BTRACE).worktree(BTRACE, wt, "add-jfr-events");
        in.sessions.add(session("Add JFR events", wt));
        in.sessions.add(session("Review the JFR events", wt));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        WorktreeGroup group = assertInstanceOf(WorktreeGroup.class, sessionNodes(row).get(0));
        assertEquals("add-jfr-events", group.branch());
        assertEquals(2, group.tasks().size());
    }

    @Test
    void worktreeWithoutTaskIsIdleWorktree() {
        Path idle = Path.of("/wt/btrace-old").toAbsolutePath();
        Path pruned = Path.of("/wt/btrace-gone").toAbsolutePath();
        In in = new In().project(BTRACE).worktree(BTRACE, idle, "old-experiment");
        in.worktrees.get(BTRACE).add(new Worktree(pruned, Optional.of("gone"), false, false, true, false,
                Optional.empty(), false));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(List.of(new IdleWorktree(idle, "old-experiment", Optional.empty(), false, false)),
                worktreeNodes(row));
        assertTrue(section(row, SectionKind.SESSIONS).isEmpty());
    }

    @Test
    void unloadedWorktreesAndIssuesStayDeferredWhileSessionsArePresent() {
        In in = new In().project(BTRACE).githubIssues(BTRACE);
        in.sessions.add(session("Eager session", BTRACE));
        in.worktrees.remove(BTRACE);

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals("Eager session", ((TaskRow) sessionNodes(row).getFirst()).session().displayName());
        assertInstanceOf(TaskNode.Deferred.class,
                section(row, SectionKind.WORKTREES).orElseThrow().children().getFirst());
        // The GitHub node exists from its settings alone, unfetched.
        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NOT_LOADED)), githubNode(row).children());
    }

    @Test
    void worktreesSectionExcludesWorktreesThatHaveSessions() {
        Path occupied = Path.of("/wt/btrace-active").toAbsolutePath();
        Path sessionless = Path.of("/wt/btrace-idle").toAbsolutePath();
        In in = new In().project(BTRACE)
                .worktree(BTRACE, occupied, "active-work")
                .worktree(BTRACE, sessionless, "idle-work");
        in.sessions.add(session("Finished task", occupied));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(List.of(new IdleWorktree(sessionless, "idle-work", Optional.empty(), false, false)),
                worktreeNodes(row));
        assertEquals(Optional.of("active-work"), ((TaskRow) sessionNodes(row).get(0)).branch());
    }

    @Test
    void aListingServedOnlyForBranchesLabelsSessionRowsAndKeepsTheWorktreesSectionAHusk() {
        Path occupied = Path.of("/wt/btrace-active").toAbsolutePath();
        Path sessionless = Path.of("/wt/btrace-idle").toAbsolutePath();
        In in = new In().project(BTRACE)
                .worktree(BTRACE, occupied, "active-work")
                .worktree(BTRACE, sessionless, "idle-work")
                .catalog(BranchRef.local("main"));
        in.sessions.add(session("Finished task", occupied));
        // Only the Branches section is open: the listing is served, but the
        // Worktrees section's own trigger never fired.
        in.worktreeSections = Set.of();

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(Optional.of("active-work"), ((TaskRow) sessionNodes(row).get(0)).branch(),
                "a session row keeps its branch label whichever section is open");
        assertEquals(List.of(new TaskNode.Deferred("Loading worktrees…")), worktreeNodes(row),
                "the unopened Worktrees section stays its loading husk");
        assertEquals(List.of("main"), branchNames(row));

        in.worktreeSections = Set.of(BTRACE);
        row = projectRow(TaskTreeModel.build(in.build()), BTRACE);
        assertEquals(List.of(new IdleWorktree(sessionless, "idle-work", Optional.empty(), false, false)),
                worktreeNodes(row), "its own trigger opens the section's rows");
    }

    @Test
    void confirmedRemovalDisappearsFromTheBuiltModelBeforeARescan() {
        Path staleOne = Path.of("/wt/btrace-old-one").toAbsolutePath();
        Path staleTwo = Path.of("/wt/btrace-old-two").toAbsolutePath();
        Path recent = Path.of("/wt/btrace-recent").toAbsolutePath();
        In in = new In().project(BTRACE)
                .worktree(BTRACE, staleOne, "old-one")
                .worktree(BTRACE, staleTwo, "old-two")
                .worktree(BTRACE, recent, "recent");
        in.lastActivity.put(staleOne, T.minus(TaskTreeModel.STALE_AFTER).minusSeconds(1));
        in.lastActivity.put(staleTwo, T.minus(TaskTreeModel.STALE_AFTER).minusSeconds(1));
        in.lastActivity.put(recent, T);

        List<TaskNode> visible = TaskTreeModel.withoutWorktrees(TaskTreeModel.build(in.build()),
                Set.of(staleOne, recent));

        ProjectRow row = projectRow(visible, BTRACE);
        StaleWorktrees stale = assertInstanceOf(StaleWorktrees.class, worktreeNodes(row).get(0));
        assertEquals(List.of(staleTwo), stale.worktrees().stream().map(IdleWorktree::worktree).toList());
        assertEquals(List.of(staleTwo), row.inactiveWorktrees().stream().map(IdleWorktree::worktree).toList(),
                "action inputs must lose the removed rows along with the presentation");
    }

    @Test
    void inactiveWorktreesOlderThanSevenDaysAreGroupedAsStale() {
        Path recent = Path.of("/wt/btrace-recent").toAbsolutePath();
        Path old = Path.of("/wt/btrace-old").toAbsolutePath();
        Path locked = Path.of("/wt/btrace-locked").toAbsolutePath();
        Path open = Path.of("/wt/btrace-open").toAbsolutePath();
        In in = new In().project(BTRACE)
                .worktree(BTRACE, recent, "recent")
                .worktree(BTRACE, old, "old")
                .worktree(BTRACE, open, "open");
        in.worktrees.get(BTRACE).add(new Worktree(locked, Optional.of("held"), false, false, false, true,
                Optional.of("keep"), false));
        in.mainRootOf.put(locked, BTRACE);
        in.lastActivity.put(recent, T.minus(TaskTreeModel.STALE_AFTER));
        in.lastActivity.put(old, T.minus(TaskTreeModel.STALE_AFTER).minusSeconds(1));
        in.lastActivity.put(locked, T.minus(TaskTreeModel.STALE_AFTER).minusSeconds(1));
        in.lastActivity.put(open, T.minus(TaskTreeModel.STALE_AFTER).minusSeconds(1));
        in.openFolders.add(open);

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);
        List<TaskNode> worktrees = worktreeNodes(row);

        assertEquals(new IdleWorktree(recent, "recent", Optional.of(T.minus(TaskTreeModel.STALE_AFTER)), false,
                        false),
                worktrees.get(0), "exactly seven days is not older than seven days");
        assertEquals(new IdleWorktree(open, "open",
                Optional.of(T.minus(TaskTreeModel.STALE_AFTER).minusSeconds(1)), false, true), worktrees.get(1),
                "an open IDE project must never be swept into bulk stale deletion");
        assertEquals(new IdleWorktree(locked, "held",
                Optional.of(T.minus(TaskTreeModel.STALE_AFTER).minusSeconds(1)), true, false), worktrees.get(2),
                "a deliberate git lock must never be swept into bulk stale deletion");
        StaleWorktrees stale = assertInstanceOf(StaleWorktrees.class, worktrees.get(3));
        assertEquals(List.of(old), stale.worktrees().stream().map(IdleWorktree::worktree).toList());
        assertEquals(List.of(recent, old, open, locked), row.inactiveWorktrees().stream()
                .map(IdleWorktree::worktree).toList(), "the project-level action must ignore the search/grouping");
    }

    @Test
    void issuesIncludeUnassignedItemsAndSortByMostRecentlyUpdated() {
        In in = new In().project(BTRACE).githubIssues(BTRACE);
        OpenIssue olderAssigned = new OpenIssue(4, "Assigned issue", Optional.of("https://example/4"),
                List.of("bug"), List.of("somebody"), Optional.of(T));
        OpenIssue newerUnassigned = new OpenIssue(9, "Unassigned issue", Optional.of("https://example/9"),
                List.of("profiling"), List.of(), Optional.of(T.plusSeconds(60)));
        in.issues.put(BTRACE, new IssueListing.Listed(List.of(olderAssigned, newerUnassigned)));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(List.of(9, 4), githubRowIds(row).stream()
                .map(id -> Integer.parseInt(id.substring(1))).toList());
    }

    @Test
    void issueSearchMatchesNumberTitleAndLabel() {
        In in = new In().project(BTRACE).githubIssues(BTRACE);
        in.issues.put(BTRACE, new IssueListing.Listed(List.of(
                new OpenIssue(9, "Allocation regression", Optional.empty(), List.of("profiling"), List.of(),
                        Optional.of(T)),
                new OpenIssue(10, "Documentation", Optional.empty(), List.of("docs"), List.of(), Optional.of(T)))));
        in.filter = "#9";

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(List.of("#9"), githubRowIds(row));
    }

    @Test
    void githubRowsLiveOnlyInsideTheGitHubNodeAndJiraRowsOnlyInsideTheirGroups() {
        In in = new In().project(BTRACE).githubIssues(BTRACE).jira(BTRACE);
        in.issues.put(BTRACE, new IssueListing.Listed(List.of(
                new OpenIssue(4, "GitHub middle", Optional.empty(), List.of(), List.of(), Optional.of(T)),
                new OpenIssue(9, "GitHub newest", Optional.empty(), List.of(), List.of(), Optional.of(T.plusSeconds(60))))));
        in.jiraGroups.put(BTRACE, List.of(
                listedGroup("Sprint", List.of(
                        jiraIssue("PROJ-1", "Jira first", List.of(), Optional.of(T)),
                        jiraIssue("PROJ-2", "Jira second", List.of(), Optional.of(T.plusSeconds(30)))))));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);
        List<TaskNode> children = issueNodes(row);

        // GitHub's node first, its rows newest first; then the Jira node,
        // whose group's rows keep the order the group's own JQL returned —
        // the model does not re-sort a user query's deliberate ORDER BY.
        assertEquals(2, children.size());
        assertInstanceOf(GitHubNode.class, children.get(0));
        assertInstanceOf(JiraNode.class, children.get(1));
        assertEquals(List.of("#9", "#4"), githubRowIds(row));
        assertEquals(List.of("PROJ-1", "PROJ-2"), jiraRowIds(row, "Sprint"));
    }

    @Test
    void groupsAppearInTheOrderTheyWereDefined() {
        In in = new In().project(BTRACE).jira(BTRACE);
        in.jiraGroups.put(BTRACE, List.of(
                listedGroup("Sprint", List.of(jiraIssue("PROJ-1", "One", List.of(), Optional.of(T)))),
                listedGroup("Bugs", List.of(jiraIssue("OPS-7", "Two", List.of(), Optional.of(T))))));

        List<TaskNode> groups = jiraNode(projectRow(TaskTreeModel.build(in.build()), BTRACE)).children();

        assertEquals(List.of("Sprint", "Bugs"), groups.stream().map(JiraGroupRow.class::cast)
                .map(group -> group.group().name()).toList());
    }

    @Test
    void anUnopenedGroupShowsItsNotLoadedChildUntilTheListingArrives() {
        In in = new In().project(BTRACE).jira(BTRACE);
        JiraGroup group = new JiraGroup("g-sprint", "Sprint", "project = DRY");
        in.jiraGroups.put(BTRACE, List.of(new JiraGroups.Listing(group, Optional.empty())));

        JiraGroupRow row = assertInstanceOf(JiraGroupRow.class,
                jiraNode(projectRow(TaskTreeModel.build(in.build()), BTRACE)).children().getFirst());
        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NOT_LOADED)), row.children());

        in.jiraGroups.put(BTRACE, List.of(listedGroup("Sprint", List.of(
                jiraIssue("PROJ-123", "Fix allocation accounting", List.of("profiling"), Optional.of(T))))));
        row = assertInstanceOf(JiraGroupRow.class,
                jiraNode(projectRow(TaskTreeModel.build(in.build()), BTRACE)).children().getFirst());
        assertEquals(List.of("PROJ-123"), row.children().stream().map(TaskTreeModelTest::issueRowId).toList());
    }

    @Test
    void aConfiguredGitHubNodeWithoutAListingShowsItsNotLoadedChild() {
        In in = new In().project(BTRACE).githubIssues(BTRACE).jira(BTRACE);

        List<TaskNode> children = issueNodes(projectRow(TaskTreeModel.build(in.build()), BTRACE));

        GitHubNode github = assertInstanceOf(GitHubNode.class, children.get(0));
        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NOT_LOADED)), github.children());
        // The Jira node stands beside it; with no groups defined it says so.
        JiraNode jira = assertInstanceOf(JiraNode.class, children.get(1));
        assertEquals(List.of(new TaskNode.Placeholder("No Jira groups")), jira.children());
    }

    @Test
    void anOpenedListingStillRunningShowsALoadingChildInsteadOfNotLoaded() {
        In in = new In().project(BTRACE).githubIssues(BTRACE).jira(BTRACE);
        JiraGroup group = new JiraGroup("g-sprint", "Sprint", "project = DRY");
        in.jiraGroups.put(BTRACE, List.of(new JiraGroups.Listing(group, Optional.empty())));
        in.pendingIssueRoots.add(BTRACE);
        in.pendingJiraGroups.add(new ListingExpansionTracker.GroupKey(BTRACE, group.id()));

        List<TaskNode> children = issueNodes(projectRow(TaskTreeModel.build(in.build()), BTRACE));

        GitHubNode github = assertInstanceOf(GitHubNode.class, children.get(0));
        assertEquals(List.of(new TaskNode.Deferred(TaskTreeModel.LOADING_ISSUES)), github.children());
        JiraGroupRow row = assertInstanceOf(JiraGroupRow.class,
                assertInstanceOf(JiraNode.class, children.get(1)).children().getFirst());
        assertEquals(List.of(new TaskNode.Deferred(TaskTreeModel.LOADING_ISSUES)), row.children());
    }

    @Test
    void neitherSourceConfiguredGivesNoIssuesSection() {
        In in = new In().project(BTRACE);

        assertTrue(section(projectRow(TaskTreeModel.build(in.build()), BTRACE), SectionKind.ISSUES).isEmpty());
    }

    @Test
    void anUndetectableRepositoryAndADisabledConnectionShowGhosts() {
        In in = new In().project(BTRACE).githubGhost(BTRACE).jiraGhost(BTRACE);

        List<TaskNode> children = issueNodes(projectRow(TaskTreeModel.build(in.build()), BTRACE));

        assertEquals(new Ghost(BTRACE, GhostSource.GITHUB), children.get(0));
        assertEquals(new Ghost(BTRACE, GhostSource.JIRA), children.get(1));
    }

    @Test
    void aFailedGroupSaysSoInsideTheGroupAndKeepsTheGitHubRows() {
        In in = new In().project(BTRACE).githubIssues(BTRACE).jira(BTRACE);
        in.issues.put(BTRACE, new IssueListing.Listed(List.of(
                new OpenIssue(9, "Allocation regression", Optional.empty(), List.of("profiling"), List.of(),
                        Optional.of(T)))));
        JiraGroup group = new JiraGroup("g-sprint", "Sprint", "project = DRY");
        in.jiraGroups.put(BTRACE, List.of(
                new JiraGroups.Listing(group, Optional.of(new JiraIssueListing.Failed("boom")))));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(List.of("#9"), githubRowIds(row));
        JiraGroupRow failed = assertInstanceOf(JiraGroupRow.class, jiraNode(row).children().getFirst());
        assertEquals(List.of(new TaskNode.ListProblem("Jira group \"Sprint\": boom")), failed.children());
    }

    @Test
    void aFailedGitHubListingAddsAProblemRowInsideItsNodeAndTheGroupsStay() {
        In in = new In().project(BTRACE).githubIssues(BTRACE).jira(BTRACE);
        in.issues.put(BTRACE, new IssueListing.Failed("gh exited 1"));
        in.jiraGroups.put(BTRACE, List.of(listedGroup("Sprint", List.of(
                jiraIssue("PROJ-123", "Fix allocation accounting", List.of("profiling"), Optional.of(T))))));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        GitHubNode github = githubNode(row);
        assertEquals(List.of(new TaskNode.ListProblem("GitHub issues: gh exited 1")), github.children());
        assertEquals(List.of("PROJ-123"), jiraRowIds(row, "Sprint"));
    }

    @Test
    void anEmptyGroupKeepsShowingWithAPlaceholder() {
        In in = new In().project(BTRACE).jira(BTRACE);
        in.jiraGroups.put(BTRACE, List.of(listedGroup("Sprint", List.of())));

        JiraGroupRow row = assertInstanceOf(JiraGroupRow.class,
                jiraNode(projectRow(TaskTreeModel.build(in.build()), BTRACE)).children().getFirst());
        assertEquals(List.of(new TaskNode.Placeholder("No issues")), row.children());
    }

    @Test
    void searchFiltersInsideGroupsAndDropsEmptyNodesAndGroups() {
        In in = new In().project(BTRACE).jira(BTRACE);
        in.jiraGroups.put(BTRACE, List.of(listedGroup("Sprint", List.of(
                jiraIssue("PROJ-123", "Fix allocation accounting", List.of("profiling"), Optional.of(T)),
                jiraIssue("OPS-7", "Inspect the agent loader", List.of("triage"), Optional.of(T))))));
        ProjectRow projectOf = projectRow(TaskTreeModel.build(in.build()), BTRACE);
        JiraGroupRow group = assertInstanceOf(JiraGroupRow.class, jiraNode(projectOf).children().getFirst());
        assertEquals(2, group.children().size());

        in.filter = "ops-7";
        assertEquals(List.of("OPS-7"), jiraRowIds(
                projectRow(TaskTreeModel.build(in.build()), BTRACE), "Sprint"));

        // A filter nothing inside matches drops the whole group — and with it
        // the Jira node, the section and the project, so the tree never shows
        // a husk.
        in.filter = "nothing-matches-this";
        assertTrue(projectRoots(TaskTreeModel.build(in.build())).isEmpty());
    }

    @Test
    void aGroupNameMatchingTheSearchShowsTheWholeGroup() {
        In in = new In().project(BTRACE).jira(BTRACE);
        in.jiraGroups.put(BTRACE, List.of(listedGroup("Sprint", List.of(
                jiraIssue("PROJ-123", "Fix allocation accounting", List.of("profiling"), Optional.of(T))))));
        in.filter = "sprin";

        JiraGroupRow group = assertInstanceOf(JiraGroupRow.class,
                jiraNode(projectRow(TaskTreeModel.build(in.build()), BTRACE)).children().getFirst());
        assertEquals(List.of("PROJ-123"), group.children().stream().map(TaskTreeModelTest::issueRowId).toList());
    }

    @Test
    void aSearchThatDoesNotNameJiraDropsAGrouplessJiraNode() {
        // No groups defined: a filter that does not name the node leaves no husk.
        In in = new In().project(BTRACE).jira(BTRACE);
        in.filter = "nothing-matches-this";
        assertTrue(projectRoots(TaskTreeModel.build(in.build())).isEmpty());

        // With a matching GitHub row the project survives — but not the Jira husk.
        In withGitHub = new In().project(BTRACE).jira(BTRACE).githubIssues(BTRACE);
        withGitHub.issues.put(BTRACE, new IssueListing.Listed(List.of(
                new OpenIssue(9, "nothing-matches-this", Optional.empty(), List.of(), List.of(), Optional.of(T)))));
        withGitHub.filter = "nothing-matches-this";
        ProjectRow row = projectRow(TaskTreeModel.build(withGitHub.build()), BTRACE);
        assertTrue(issueNodes(row).stream().noneMatch(JiraNode.class::isInstance));
    }

    @Test
    void aGrouplessJiraNodeStaysWhenTheItemFilterIsEmptyOrNamesJira() {
        for (String filter : List.of("", "btr", "jir")) {
            In in = new In().project(BTRACE).jira(BTRACE);
            in.filter = filter;
            JiraNode jira = jiraNode(projectRow(TaskTreeModel.build(in.build()), BTRACE));
            assertEquals(List.of(new TaskNode.Placeholder("No Jira groups")), jira.children(), filter);
        }
    }

    @Test
    void anAnsweredEmptyListingUsesTheSharedNoIssuesText() {
        In in = new In().project(BTRACE).githubIssues(BTRACE).jira(BTRACE);
        in.issues.put(BTRACE, new IssueListing.Listed(List.of()));
        in.jiraGroups.put(BTRACE, List.of(listedGroup("Sprint", List.of())));
        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NO_ISSUES)), githubNode(row).children());
        JiraGroupRow group = assertInstanceOf(JiraGroupRow.class, jiraNode(row).children().getFirst());
        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NO_ISSUES)), group.children());
    }

    @Test
    void anAnsweredEmptyListingBadgesZeroIssues() {
        // Model output fed to the renderer's discriminator: the two must agree on the text.
        In in = new In().project(BTRACE).githubIssues(BTRACE).jira(BTRACE);
        in.issues.put(BTRACE, new IssueListing.Listed(List.of()));
        in.jiraGroups.put(BTRACE, List.of(listedGroup("Sprint", List.of())));
        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(Optional.of("0 issues"), TaskTreeRenderer.githubIssueCountBadge(githubNode(row)));
        JiraGroupRow group = assertInstanceOf(JiraGroupRow.class, jiraNode(row).children().getFirst());
        assertEquals(Optional.of("0 issues"), TaskTreeRenderer.issueCountBadge(group));
    }

    @Test
    void searchMatchesJiraKeysSummariesLabelsAndGitHubNumbers() {
        List<OpenIssue> github = List.of(
                new OpenIssue(9, "Allocation regression", Optional.empty(), List.of("bug"), List.of(),
                        Optional.of(T)));
        List<JiraIssue> jira = List.of(
                jiraIssue("PROJ-123", "Fix allocation accounting", List.of("profiling"), Optional.of(T)),
                jiraIssue("OPS-7", "Inspect the agent loader", List.of("triage"), Optional.of(T)));

        assertEquals(List.of("PROJ-123"), issueIdsMatching("proj-12", github, jira));
        assertEquals(List.of("OPS-7"), issueIdsMatching("inspect", github, jira));
        assertEquals(List.of("OPS-7"), issueIdsMatching("TRIAGE", github, jira));
        assertEquals(List.of("#9"), issueIdsMatching("#9", github, jira));
    }

    private static List<String> issueIdsMatching(String filter, List<OpenIssue> github, List<JiraIssue> jira) {
        In in = new In().project(BTRACE).githubIssues(BTRACE).jira(BTRACE);
        in.issues.put(BTRACE, new IssueListing.Listed(github));
        in.jiraGroups.put(BTRACE, List.of(listedGroup("All", jira)));
        in.filter = filter;

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);
        List<String> ids = new ArrayList<>();
        // An unfetched GitHub node stays visible under any filter — its rows
        // could still match — but only a present node contributes rows.
        if (issueNodes(row).stream().anyMatch(GitHubNode.class::isInstance)) {
            ids.addAll(githubRowIds(row));
        }
        // The Jira node goes the way of its groups: present when it has
        // something to show (definitions or rows), gone when every group
        // was dropped.
        issueNodes(row).stream().filter(JiraNode.class::isInstance).map(JiraNode.class::cast).findFirst()
                .ifPresent(node -> node.children().stream().filter(JiraGroupRow.class::isInstance)
                        .map(JiraGroupRow.class::cast)
                        .forEach(group -> group.children().stream().map(TaskTreeModelTest::issueRowId)
                                .forEach(ids::add)));
        return ids;
    }


    @Test
    void aRunningTaskFromAnotherWorktreeShownInThisWindowIsHere() {
        Path feature = Path.of("/wt/btrace-feature").toAbsolutePath();
        In in = new In().project(BTRACE).worktree(BTRACE, feature, "feature").current(BTRACE, BTRACE);
        ManagedAgentSession task = session("Hosted task", feature);
        in.sessions.add(task);
        in.running.add(task.id());
        in.hosts.put(task.id(), new TaskTreeModel.Host(BTRACE, "btrace"));

        TaskRow row = (TaskRow) sessionNodes(projectRow(TaskTreeModel.build(in.build()), BTRACE)).get(0);

        assertEquals(new TaskPlacement.Here(), row.placement());
    }

    @Test
    void mainCheckoutTaskHasDefaultBranchAndThisWindow() {
        In in = new In().project(BTRACE).current(BTRACE, BTRACE);
        in.sessions.add(session("Explain the agent loader", BTRACE));

        TaskRow row = (TaskRow) sessionNodes(projectRow(TaskTreeModel.build(in.build()), BTRACE)).get(0);

        assertEquals(Optional.of("main"), row.branch());
        assertTrue(row.isThisWindow());
    }

    @Test
    void filterMatchesTaskNameOrBranchCaseInsensitive() {
        Path wt = Path.of("/wt/btrace-jfr").toAbsolutePath();
        In in = new In().project(BTRACE).project(ALPHA).project(DRYDOCK).current(DRYDOCK, DRYDOCK)
                .worktree(BTRACE, wt, "add-jfr-events");
        in.sessions.add(session("Sampling events", wt));
        in.sessions.add(session("Unrelated", ALPHA));
        in.filter = "JFR";

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        assertEquals(List.of(DRYDOCK, BTRACE), projectRoots(nodes));
        assertEquals(1, projectRow(nodes, BTRACE).children().size());
    }

    @Test
    void plainSearchMatchingAProjectNameShowsTheWholeProject() {
        Path other = Path.of("/wt/btrace-other").toAbsolutePath();
        In in = new In().project(BTRACE).project(ALPHA).worktree(BTRACE, other, "other");
        in.sessions.add(session("Sampling events", BTRACE));
        in.sessions.add(session("Unrelated", other));
        in.filter = "btrace";

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        // Alpha matches neither by name nor by items, so it stays hidden.
        assertEquals(List.of(BTRACE), projectRoots(nodes));
        // Both sessions show: the project name matched, so the whole project is the answer.
        assertEquals(List.of("Sampling events", "Unrelated"), sessionNames(nodes, BTRACE));
    }

    private static List<String> sessionNames(List<TaskNode> nodes, Path root) {
        return sessionNodes(projectRow(nodes, root)).stream()
                .map(TaskRow.class::cast).map(task -> task.session().displayName()).toList();
    }

    @Test
    void aProjectCountsItsRunningTasksEvenWhenTheSearchHidesThem() {
        In in = new In().project(BTRACE).current(BTRACE, BTRACE);
        ManagedAgentSession hidden = session("Unrelated work", BTRACE.resolve("a"));
        in.sessions.add(hidden);
        in.running.add(hidden.id());
        in.filter = "nothing matches this";

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(List.of(), row.children());
        assertEquals(1, row.running(), "Remove's warning must not depend on the search box");
    }

    @Test
    void missingProjectFolderIsShownNotDropped() {
        In in = new In().project(ALPHA).project(BTRACE);
        in.missing.add(BTRACE);

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        assertTrue(projectRow(nodes, BTRACE).folderMissing());
        assertEquals(List.of(ALPHA, BTRACE), projectRoots(nodes));
    }

    @Test
    void sessionWithUnresolvableWorkingDirectoryFallsBackToPathPrefix() {
        In in = new In().project(BTRACE);
        Path removedElsewhere = BTRACE.resolve("nested/dir");
        in.sessions.add(session("Orphaned by a manual worktree remove", removedElsewhere));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);

        assertEquals(1, sessionNodes(row).size());
        // The removed worktree's directory sits under the main checkout, so
        // prefix-based branch resolution badges the session with the main
        // worktree's branch (same rule as any main-checkout subdirectory).
        assertEquals(Optional.of("main"), ((TaskRow) sessionNodes(row).get(0)).branch());
    }

    @Test
    void sessionWhoseWorktreeVanishedStaysUnderItsRecordedProject() {
        // The default layout: <base>/<repo>-<slug>, never under the main
        // checkout, so no path prefix can place it once git forgets it.
        In in = new In().project(DRYDOCK);
        ManagedAgentSession orphan = session("Removed outside Drydock", Path.of("/wt/drydock-gone").toAbsolutePath());
        in.sessions.add(orphan);
        in.recordedRoots.put(orphan.repositoryId(), DRYDOCK);

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), DRYDOCK);

        assertEquals(1, sessionNodes(row).size());
        assertEquals(orphan.id(), ((TaskRow) sessionNodes(row).get(0)).session().id());
    }

    @Test
    void sessionsOfUnregisteredOtherProjectsAreHidden() {
        In in = new In().project(ALPHA).current(ALPHA, ALPHA);
        in.mainRootOf.put(BTRACE, BTRACE);
        in.sessions.add(session("Somewhere else", BTRACE));

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        assertEquals(1, nodes.size());
        assertEquals(List.of(), projectRow(nodes, ALPHA).children());
    }

    @Test
    void terminalAgentSessionsAreHidden() {
        In in = new In().project(ALPHA);
        in.sessions.add(session("A shell", ALPHA, AgentKind.TERMINAL, T));

        assertEquals(List.of(), projectRow(TaskTreeModel.build(in.build()), ALPHA).children());
    }

    @Test
    void taskRowsCarryTheModelSResumabilityAnswer() {
        In in = new In().project(ALPHA);
        ManagedAgentSession gone = session("Conversation gone", ALPHA.resolve("gone"))
                .withAgentSessionId(Optional.of("cli-gone"));
        ManagedAgentSession cold = session("Cold answer", ALPHA.resolve("cold"))
                .withAgentSessionId(Optional.of("cli-cold"));
        ManagedAgentSession fresh = session("Never started", ALPHA.resolve("fresh"));
        ManagedAgentSession live = session("Live session", ALPHA.resolve("live"))
                .withAgentSessionId(Optional.of("cli-live"));
        in.sessions.addAll(List.of(gone, cold, fresh, live));
        in.running.add(live.id());
        in.resumable = Map.of(gone.id(), false, live.id(), true);

        List<TaskNode> rows = sessionNodes(projectRow(TaskTreeModel.build(in.build()), ALPHA));

        // A warmed answer wins; cold, a stopped session with an agent id keeps
        // Resume; no agent id, nothing to resume; running is never resumable.
        Map<String, Boolean> byName = new HashMap<>();
        rows.forEach(node -> {
            TaskRow task = (TaskRow) node;
            byName.put(task.session().displayName(), task.resumable());
        });
        assertFalse(byName.get("Conversation gone"), "the warmed cache answer wins");
        assertTrue(byName.get("Cold answer"), "cold, a stopped session with an agent id keeps Resume");
        assertFalse(byName.get("Never started"), "no agent session id means nothing to resume into");
        assertFalse(byName.get("Live session"), "a running session is never resumable");
    }

    @Test
    void needsYouFirstThenRunningThenMostRecent() {
        In in = new In().project(ALPHA);
        ManagedAgentSession old = session("old", ALPHA, AgentKind.CLAUDE, T);
        ManagedAgentSession recent = session("recent", ALPHA.resolve("a"), AgentKind.CLAUDE, T.plusSeconds(60));
        ManagedAgentSession running = session("running", ALPHA.resolve("b"), AgentKind.CLAUDE, T);
        ManagedAgentSession waiting = session("waiting", ALPHA.resolve("c"), AgentKind.CLAUDE, T);
        in.sessions.addAll(List.of(old, recent, running, waiting));
        in.running.addAll(List.of(running.id(), waiting.id()));
        in.activity.put(waiting.id(), Optional.of(SessionActivity.NEEDS_ATTENTION));

        ProjectRow project = projectRow(TaskTreeModel.build(in.build()), ALPHA);
        Section sessions = section(project, SectionKind.SESSIONS).orElseThrow();
        assertEquals(List.of(SectionKind.ACTIVE, SectionKind.INACTIVE), sessions.children().stream()
                .map(Section.class::cast).map(Section::kind).toList());
        List<String> order = sessionNodes(project).stream()
                .map(node -> ((TaskRow) node).session().displayName()).toList();

        assertEquals(List.of("waiting", "running", "recent", "old"), order);
    }

    @Test
    void sessionsLaunchedForAReviewGetTheirOwnNodeUnderSessions() {
        In in = new In().project(ALPHA);
        ManagedAgentSession working = session("working", ALPHA, AgentKind.CLAUDE, T);
        ManagedAgentSession idle = session("idle", ALPHA.resolve("a"), AgentKind.CLAUDE, T);
        ManagedAgentSession review = session("Review pr-7", ALPHA.resolve("b"), AgentKind.CLAUDE, T)
                .withReviewSession(true);
        ManagedAgentSession doneReview = session("Review pr-5", ALPHA.resolve("c"), AgentKind.CLAUDE, T)
                .withReviewSession(true);
        in.sessions.addAll(List.of(working, idle, review, doneReview));
        in.running.addAll(List.of(working.id(), review.id()));

        Section sessions = section(projectRow(TaskTreeModel.build(in.build()), ALPHA), SectionKind.SESSIONS)
                .orElseThrow();
        assertEquals(List.of(SectionKind.ACTIVE, SectionKind.INACTIVE, SectionKind.REVIEWS),
                sessions.children().stream().map(Section.class::cast).map(Section::kind).toList());
        // A running review is not among the active sessions, nor a stopped one among the inactive.
        assertEquals(List.of(List.of("working"), List.of("idle"), List.of("Review pr-7", "Review pr-5")),
                sessions.children().stream().map(Section.class::cast).map(group -> group.children().stream()
                        .map(node -> ((TaskRow) node).session().displayName()).toList()).toList());
    }

    @Test
    void aProjectWithOnlyReviewSessionsShowsThemUnderReviewsAlone() {
        In in = new In().project(ALPHA);
        in.sessions.add(session("Review pr-7", ALPHA, AgentKind.CLAUDE, T).withReviewSession(true));

        Section sessions = section(projectRow(TaskTreeModel.build(in.build()), ALPHA), SectionKind.SESSIONS)
                .orElseThrow();
        assertEquals(List.of(SectionKind.REVIEWS),
                sessions.children().stream().map(Section.class::cast).map(Section::kind).toList());
    }

    @Test
    void pullRequestsExcludeDraftsAndCheckedOutOnesNewestFirst() {
        In in = new In().project(DRYDOCK).worktree(DRYDOCK, Path.of("/wt/drydock-feature").toAbsolutePath(), "feature/taken");
        in.pullRequestContainers.add(DRYDOCK);
        in.pullRequests.put(DRYDOCK, new PullRequestListing.Listed(List.of(
                pullRequest(12, "Old one", "feature/old", false),
                pullRequest(40, "New one", "feature/new", false),
                pullRequest(41, "A draft", "feature/draft", true),
                pullRequest(42, "Already local", "feature/taken", false))));
        in.pullRequestDedupWorktrees.put(DRYDOCK, List.of(linked(Path.of("/wt/drydock-feature").toAbsolutePath(), "feature/taken")));

        List<TaskNode> rows = pullRequestNodes(projectRow(TaskTreeModel.build(in.build()), DRYDOCK));

        assertEquals(List.of(40, 12), rows.stream().map(PullRequestRow.class::cast)
                .map(row -> row.pullRequest().number()).toList());
    }

    @Test
    void aCheckedOutPrBranchIsRecognisedAsItsPullRequest() {
        In in = new In().project(DRYDOCK);
        in.pullRequestContainers.add(DRYDOCK);
        in.pullRequests.put(DRYDOCK, new PullRequestListing.Listed(List.of(
                pullRequest(7, "Checked out under pr-7", "feature/x", false))));
        // The worktree holds the pr-<n> branch a drydock checkout creates,
        // not the PR's own head branch.
        in.pullRequestDedupWorktrees.put(DRYDOCK, List.of(linked(Path.of("/wt/drydock-pr-7").toAbsolutePath(), "pr-7")));

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), DRYDOCK);

        assertTrue(section(row, SectionKind.PULL_REQUESTS).isEmpty());
    }

    @Test
    void pullRequestSearchMatchesNumberTitleAndBranch() {
        List<OpenPullRequest> pullRequests = List.of(
                pullRequest(9, "Number-only row", "feature/number-only", false),
                pullRequest(10, "Branch-only row", "feature/branch-probe", false),
                pullRequest(11, "Title probe row", "feature/title-only", false),
                pullRequest(12, "Unrelated", "feature/unrelated", false));

        assertEquals(List.of(9), pullRequestNumbersMatching("#9", pullRequests));
        assertEquals(List.of(10), pullRequestNumbersMatching("branch-probe", pullRequests));
        assertEquals(List.of(11), pullRequestNumbersMatching("Title probe", pullRequests));
        // A filter that matches nothing hides the project row entirely
        // (the same rule tasks follow), so no project row is the answer.
        In none = new In().project(DRYDOCK);
        none.pullRequestContainers.add(DRYDOCK);
        none.pullRequests.put(DRYDOCK, new PullRequestListing.Listed(pullRequests));
        none.filter = "missing";
        assertEquals(List.of(), projectRoots(TaskTreeModel.build(none.build())));
    }

    private static List<Integer> pullRequestNumbersMatching(String filter, List<OpenPullRequest> pullRequests) {
        In in = new In().project(DRYDOCK);
        in.pullRequestContainers.add(DRYDOCK);
        in.pullRequests.put(DRYDOCK, new PullRequestListing.Listed(pullRequests));
        in.filter = filter;

        return pullRequestNodes(projectRow(TaskTreeModel.build(in.build()), DRYDOCK)).stream()
                .map(PullRequestRow.class::cast)
                .map(row -> row.pullRequest().number())
                .toList();
    }

    @Test
    void unloadedPullRequestsStayDeferredWhileSessionsArePresent() {
        In in = new In().project(DRYDOCK);
        in.pullRequestContainers.add(DRYDOCK);
        in.sessions.add(session("A task", DRYDOCK));

        List<TaskNode> children = section(projectRow(TaskTreeModel.build(in.build()), DRYDOCK),
                SectionKind.PULL_REQUESTS).orElseThrow().children();

        assertEquals(List.of(new TaskNode.Deferred("Loading pull requests…")), children);
    }

    @Test
    void failedPullRequestListingIsAProblemRowInsideItsSection() {
        In in = new In().project(DRYDOCK);
        in.pullRequestContainers.add(DRYDOCK);
        in.pullRequests.put(DRYDOCK, new PullRequestListing.Failed("gh pr list exited 1"));

        List<TaskNode> children = pullRequestNodes(projectRow(TaskTreeModel.build(in.build()), DRYDOCK));

        assertEquals(List.of(new TaskNode.ListProblem("GitHub pull requests: gh pr list exited 1")), children);
    }

    @Test
    void unsupportedPullRequestListingGetsNoSection() {
        In in = new In().project(DRYDOCK);
        in.pullRequestContainers.add(DRYDOCK);
        in.pullRequests.put(DRYDOCK, new PullRequestListing.Unsupported());

        assertTrue(section(projectRow(TaskTreeModel.build(in.build()), DRYDOCK),
                SectionKind.PULL_REQUESTS).isEmpty());
    }

    // --- Carried PR health: rows carry what the inputs hold, root-scoped ---

    private static OpenPullRequest failingPullRequest(int number, String headBranch, boolean draft) {
        return new OpenPullRequest(number, "Failing " + number, headBranch, "main", draft, Optional.empty(),
                Optional.empty(), true, Set.of(CiFailure.FAILURE));
    }

    private static BranchPullRequest branchPullRequest(int number, String head, boolean conflicting,
                                                       Set<CiFailure> failures) {
        return new BranchPullRequest(number, PrLifecycle.OPEN, false, head, "PR " + number, Optional.empty(),
                conflicting, failures);
    }

    private static TaskRow sessionRow(List<TaskNode> nodes, Path root, ManagedSessionId id) {
        return sessionNodes(projectRow(nodes, root)).stream().map(TaskRow.class::cast)
                .filter(row -> row.session().id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void twoRootsListingTheSameNumberOnTheSameBranchKeepTheirOwnHealth() {
        OpenPullRequest failingInBtrace = failingPullRequest(12, "feature/shared", false);
        OpenPullRequest healthyInAlpha = pullRequest(12, "Healthy 12", "feature/shared", false);
        In in = new In().project(BTRACE).project(ALPHA);
        in.pullRequestContainers.addAll(List.of(BTRACE, ALPHA));
        in.pullRequests.put(BTRACE, new PullRequestListing.Listed(List.of(failingInBtrace)));
        in.pullRequests.put(ALPHA, new PullRequestListing.Listed(List.of(healthyInAlpha)));

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        PullRequestRow btrace = (PullRequestRow) pullRequestNodes(projectRow(nodes, BTRACE)).get(0);
        PullRequestRow alpha = (PullRequestRow) pullRequestNodes(projectRow(nodes, ALPHA)).get(0);
        assertEquals(new PullRequestRow(BTRACE, failingInBtrace), btrace, "the listing's record, verbatim");
        assertEquals(new PullRequestRow(ALPHA, healthyInAlpha), alpha);
        assertFalse(alpha.pullRequest().conflicting());
        assertEquals(Set.of(), alpha.pullRequest().ciFailures(), "no health leaks across roots");
    }

    @Test
    void healthNeverChangesPullRequestRowMembershipOrSearch() {
        // A failing draft and a failing checked-out PR stay excluded; a
        // failing open PR is kept, and the search narrows on the same text.
        In in = new In().project(DRYDOCK);
        in.pullRequestContainers.add(DRYDOCK);
        in.pullRequests.put(DRYDOCK, new PullRequestListing.Listed(List.of(
                failingPullRequest(40, "feature/open", false),
                failingPullRequest(41, "feature/draft", true),
                failingPullRequest(42, "feature/taken", false),
                pullRequest(43, "Healthy", "feature/healthy", false))));
        in.pullRequestDedupWorktrees.put(DRYDOCK, List.of(linked(Path.of("/wt/drydock-taken").toAbsolutePath(), "feature/taken")));

        List<TaskNode> rows = pullRequestNodes(projectRow(TaskTreeModel.build(in.build()), DRYDOCK));
        assertEquals(List.of(43, 40), rows.stream().map(PullRequestRow.class::cast)
                .map(row -> row.pullRequest().number()).toList());

        in.filter = "feature/open";
        List<TaskNode> searched = pullRequestNodes(projectRow(TaskTreeModel.build(in.build()), DRYDOCK));
        assertEquals(List.of(new PullRequestRow(DRYDOCK, failingPullRequest(40, "feature/open", false))), searched,
                "the searched row still carries its health");
    }

    @Test
    void sessionRowsCarryTheirOwnJoinedPullRequestHealthPerRoot() {
        Path btraceWt = Path.of("/wt/btrace-shared").toAbsolutePath();
        Path alphaWt = Path.of("/wt/alpha-shared").toAbsolutePath();
        In in = new In().project(BTRACE).project(ALPHA)
                .worktree(BTRACE, btraceWt, "feature/shared").worktree(ALPHA, alphaWt, "feature/shared");
        ManagedAgentSession inBtrace = session("Btrace work", btraceWt);
        ManagedAgentSession inAlpha = session("Alpha work", alphaWt);
        ManagedAgentSession unjoined = session("No PR", BTRACE);
        in.sessions.addAll(List.of(inBtrace, inAlpha, unjoined));
        BranchPullRequest failing = branchPullRequest(12, "feature/shared", true, Set.of(CiFailure.ERROR));
        BranchPullRequest healthy = branchPullRequest(12, "feature/shared", false, Set.of());
        in.pullRequestsBySession.put(inBtrace.id(), failing);
        in.pullRequestsBySession.put(inAlpha.id(), healthy);

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        assertEquals(Optional.of(failing), sessionRow(nodes, BTRACE, inBtrace.id()).branchPullRequest());
        assertEquals(Optional.of(healthy), sessionRow(nodes, ALPHA, inAlpha.id()).branchPullRequest(),
                "same branch and number in another root: its own answer, no contamination");
        assertEquals(Optional.empty(), sessionRow(nodes, BTRACE, unjoined.id()).branchPullRequest(),
                "a session the join did not match carries nothing");
    }

    @Test
    void sessionRowsCarryTheirBabysittingPartAndTheScopedInputsKeepIt() {
        Path watchedWt = Path.of("/wt/btrace-watched").toAbsolutePath();
        Path babysitterWt = Path.of("/wt/btrace--babysit-pr12").toAbsolutePath();
        In in = new In().project(BTRACE).worktree(BTRACE, watchedWt, "feature/watched")
                .worktree(BTRACE, babysitterWt, "HEAD");
        ManagedAgentSession watched = session("Watched", watchedWt);
        ManagedAgentSession babysitter = session("babysit PR #12", babysitterWt);
        ManagedAgentSession plain = session("Plain", BTRACE);
        in.sessions.addAll(List.of(watched, babysitter, plain));
        in.babysit.putAll(SessionBabysit.join(List.of(new BabysitPairing(babysitter.id(),
                watched.id(), watched.repositoryId(), 12, BabysitState.WATCHING)), List.of()));

        for (TaskTreeModel.Inputs inputs : List.of(in.build(),
                in.build().withScope("", List.of(), List.of(), Optional.empty()),
                in.build().withMatchRefs(Map.of(), Map.of()))) {
            List<TaskNode> nodes = TaskTreeModel.build(inputs);
            TaskRow watchedRow = sessionRow(nodes, BTRACE, watched.id());
            assertEquals(Optional.of(SessionBabysit.Role.WATCHED), watchedRow.babysit().map(SessionBabysit::role));
            // The active babysitter is hidden by default: not nested, not a row.
            assertTrue(watchedRow.babysitters().isEmpty());
            assertTrue(sessionNodes(projectRow(nodes, BTRACE)).stream().map(TaskRow.class::cast)
                    .noneMatch(row -> row.session().id().equals(babysitter.id())),
                    "the babysitter is never a row of its own");
            // The detached worktree the babysitter runs in stays occupied —
            // it is not offered for Start while the engagement is on.
            Optional<Section> worktrees = section(projectRow(nodes, BTRACE), SectionKind.WORKTREES);
            assertTrue(worktrees.isEmpty() || worktrees.get().children().stream()
                            .noneMatch(node -> node instanceof TaskNode.IdleWorktree idle
                                    && idle.worktree().equals(babysitterWt)),
                    "the babysitter's worktree is not a sessionless worktree");
            assertEquals(Optional.empty(), sessionRow(nodes, BTRACE, plain.id()).babysit());
        }
    }

    @Test
    void anActiveBabysitterWithNoVisibleWatchedSessionIsHidden() {
        Path babysitterWt = Path.of("/wt/btrace--babysit-pr12").toAbsolutePath();
        In in = new In().project(BTRACE).worktree(BTRACE, babysitterWt, "HEAD");
        ManagedAgentSession babysitter = session("babysit PR #12", babysitterWt);
        in.sessions.add(babysitter);
        in.babysit.putAll(SessionBabysit.join(List.of(new BabysitPairing(babysitter.id(),
                ManagedSessionId.newId(), babysitter.repositoryId(), 12, BabysitState.WATCHING)), List.of()));
        in.running.add(babysitter.id());

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), BTRACE);
        assertTrue(section(row, SectionKind.SESSIONS).isEmpty(),
                "the watched session's row exists nowhere, so the babysitter is hidden");
        Optional<Section> worktrees = section(row, SectionKind.WORKTREES);
        assertTrue(worktrees.isEmpty() || worktrees.get().children().stream()
                        .noneMatch(node -> node instanceof IdleWorktree idle && idle.worktree().equals(babysitterWt)),
                "the hidden babysitter's worktree is not offered as sessionless");
        assertEquals(1, row.running(), "a running hidden babysitter contributes to the project count");
    }

    @Test
    void aSearchHitOnTheHiddenBabysitterDoesNotShowIt() {
        Path watchedWt = Path.of("/wt/btrace-watched").toAbsolutePath();
        Path babysitterWt = Path.of("/wt/btrace--babysit-pr12").toAbsolutePath();
        In in = new In().project(BTRACE).worktree(BTRACE, watchedWt, "feature/watched")
                .worktree(BTRACE, babysitterWt, "HEAD");
        ManagedAgentSession watched = session("Watched", watchedWt);
        ManagedAgentSession babysitter = session("babysit PR #12", babysitterWt);
        in.sessions.addAll(List.of(watched, babysitter));
        in.babysit.putAll(SessionBabysit.join(List.of(new BabysitPairing(babysitter.id(),
                watched.id(), watched.repositoryId(), 12, BabysitState.WATCHING)), List.of()));
        in.filter = "babysit";

        List<TaskNode> nodes = TaskTreeModel.build(in.build());
        assertTrue(nodes.stream().noneMatch(n -> n instanceof ProjectRow p
                && sessionNodes(p).stream().map(TaskRow.class::cast)
                        .anyMatch(r -> r.session().id().equals(babysitter.id()))));
    }

    @Test
    void aHostedSessionKeepsItsOwnRootBranchAndPullRequestNotTheHostWindows() {
        // Running in another window whose base is ALPHA: the row still sits
        // under its own main checkout with its worktree's branch and the
        // join's answer for that session id.
        Path feature = Path.of("/wt/btrace-feature").toAbsolutePath();
        In in = new In().project(BTRACE).project(ALPHA).worktree(BTRACE, feature, "feature/hosted")
                .current(ALPHA, ALPHA);
        ManagedAgentSession hosted = session("Hosted elsewhere", feature.resolve("sub/dir"));
        // A subdirectory git does not list: placed by its recorded main checkout.
        in.recordedRoots.put(hosted.repositoryId(), BTRACE);
        in.sessions.add(hosted);
        in.running.add(hosted.id());
        in.hosts.put(hosted.id(), new TaskTreeModel.Host(Path.of("/wt/other-window").toAbsolutePath(), "alpha"));
        BranchPullRequest failing = branchPullRequest(7, "feature/hosted", false, Set.of(CiFailure.FAILURE));
        in.pullRequestsBySession.put(hosted.id(), failing);

        List<TaskNode> nodes = TaskTreeModel.build(in.build());

        TaskRow row = sessionRow(nodes, BTRACE, hosted.id());
        assertEquals(Optional.of("feature/hosted"), row.branch(), "the deepest listed worktree's branch");
        assertEquals(Optional.of(failing), row.branchPullRequest());
        assertTrue(projectRow(nodes, ALPHA).children().isEmpty(), "never placed under the window's root");
    }

    // -- the tree's scope: the project: chip, pr: and issue: terms ---------

    @Test
    void aFocusedProjectHidesEveryOtherProjectRow() {
        In in = new In().project(DRYDOCK).project(BTRACE);
        in.sessions.add(session("A task", DRYDOCK));
        in.sessions.add(session("Another task", BTRACE));

        List<TaskNode> nodes = TaskTreeModel.build(in.build().withScope("", List.of(), List.of(),
                Optional.of(DRYDOCK)));

        assertEquals(List.of(DRYDOCK), projectRoots(nodes));
    }

    @Test
    void aFocusOnAnUnregisteredRootShowsNothingNotEvenTheAddRow() {
        In in = new In().project(BTRACE).current(ALPHA, ALPHA);

        List<TaskNode> nodes = TaskTreeModel.build(in.build().withScope("", List.of(), List.of(),
                Optional.of(ALPHA)));

        assertTrue(nodes.isEmpty(), "the panel clears such a focus on the next apply; the tree shows nothing");
    }

    @Test
    void aPrTermFiltersPullRequestRowsAndHidesProjectsWithoutHits() {
        In in = new In().project(DRYDOCK).project(BTRACE);
        in.pullRequestContainers.add(DRYDOCK);
        in.pullRequestContainers.add(BTRACE);
        in.pullRequests.put(DRYDOCK, new PullRequestListing.Listed(List.of(
                pullRequest(12, "The one", "feature/one", false))));
        in.pullRequests.put(BTRACE, new PullRequestListing.Listed(List.of(
                pullRequest(40, "Another", "feature/another", false))));

        List<TaskNode> nodes = TaskTreeModel.build(in.build().withScope("", List.of("12"), List.of(),
                Optional.empty()));

        assertEquals(List.of(DRYDOCK), projectRoots(nodes));
        assertEquals(List.of(12), pullRequestNodes(projectRow(nodes, DRYDOCK)).stream()
                .map(PullRequestRow.class::cast).map(row -> row.pullRequest().number()).toList());
    }

    @Test
    void anIssueTermFiltersGithubAndJiraRows() {
        In in = new In().project(BTRACE).githubIssues(BTRACE).jira(BTRACE);
        in.issues.put(BTRACE, new IssueListing.Listed(List.of(
                new OpenIssue(4, "Allocation regression", Optional.empty(), List.of(), List.of(), Optional.of(T)))));
        in.jiraGroups.put(BTRACE, List.of(listedGroup("Sprint", List.of(
                jiraIssue("PROJ-1", "Jira first", List.of(), Optional.of(T)),
                jiraIssue("PROJ-2", "Jira second", List.of(), Optional.of(T))))));

        List<TaskNode> nodes = TaskTreeModel.build(in.build().withScope("", List.of(), List.of("2"),
                Optional.empty()));

        // Only PROJ-2's group row survives; the GitHub node, whose issue
        // matches no term, is omitted rather than saying "No issues".
        ProjectRow row = projectRow(nodes, BTRACE);
        assertEquals(List.of("PROJ-2"), jiraRowIds(row, "Sprint"));
        List<TaskNode> issueChildren = issueNodes(row);
        assertTrue(issueChildren.stream().noneMatch(GitHubNode.class::isInstance),
                "a term-filtered GitHub node with nothing left is hidden");
    }

    @Test
    void prAndIssueTermsConstrainTheirRowsEvenUnderANameMatch() {
        In in = new In().project(DRYDOCK);
        in.pullRequestContainers.add(DRYDOCK);
        in.pullRequests.put(DRYDOCK, new PullRequestListing.Listed(List.of(
                pullRequest(9, "Number-only row", "feature/number-only", false))));

        // The project's name matches the plain text, which keeps the whole
        // project — but the pr: term still narrows its pull requests.
        List<TaskNode> nodes = TaskTreeModel.build(in.build().withScope("drydock", List.of("40"), List.of(),
                Optional.empty()));

        assertEquals(List.of(DRYDOCK), projectRoots(nodes));
        assertTrue(section(projectRow(nodes, DRYDOCK), SectionKind.PULL_REQUESTS).isEmpty(),
                "no pull request matches the term, so the section is absent");
    }

    private static SearchRefs.ItemRefs refs(boolean pr, boolean issue) {
        return new SearchRefs.ItemRefs(pr ? List.of(SearchTerms.PrRef.of(12, "Fix", "feature/fix")) : List.of(),
                issue ? List.of(new SearchTerms.IssueRef("PROJ-5", Optional.empty())) : List.of());
    }

    @Test
    void combinedTermsMustBeSatisfiedByTheSameVisibleSession() {
        In in = new In().project(DRYDOCK);
        ManagedAgentSession prOnly = session("PR only", DRYDOCK);
        ManagedAgentSession issueOnly = session("Issue only", DRYDOCK);
        in.sessions.add(prOnly);
        in.sessions.add(issueOnly);
        Map<ManagedSessionId, SearchRefs.ItemRefs> split = Map.of(
                prOnly.id(), refs(true, false), issueOnly.id(), refs(false, true));

        List<TaskNode> splitNodes = TaskTreeModel.build(in.build()
                .withScope("", List.of("12"), List.of("5"), Optional.empty())
                .withMatchRefs(split, Map.of()));
        List<TaskNode> sameItemNodes = TaskTreeModel.build(in.build()
                .withScope("", List.of("12"), List.of("5"), Optional.empty())
                .withMatchRefs(Map.of(prOnly.id(), refs(true, true)), Map.of()));

        assertTrue(splitNodes.stream().noneMatch(ProjectRow.class::isInstance),
                "separate sessions cannot satisfy the two reference categories together");
        assertEquals(List.of(DRYDOCK), projectRoots(sameItemNodes));
    }

    @Test
    void aMatchingLooseTaskCanKeepAnOtherwiseEmptyProjectVisible() {
        In in = new In().project(DRYDOCK).project(BTRACE);
        Map<Path, List<SearchRefs.LooseTaskRefs>> looseRefs = Map.of(DRYDOCK,
                List.of(new SearchRefs.LooseTaskRefs("Standalone task", refs(true, false))));

        List<TaskNode> nodes = TaskTreeModel.build(in.build()
                .withScope("", List.of("12"), List.of(), Optional.empty())
                .withMatchRefs(Map.of(), looseRefs));

        assertEquals(List.of(DRYDOCK), projectRoots(nodes));
        assertTrue(projectRow(nodes, DRYDOCK).children().isEmpty(),
                "a loose task match need not fabricate a visible tree child");
    }

    @Test
    void sessionAndLooseTaskReferencesMustPassThePlainTextItemFilter() {
        In in = new In().project(DRYDOCK);
        ManagedAgentSession session = session("PR session", DRYDOCK);
        in.sessions.add(session);

        List<TaskNode> hiddenSession = TaskTreeModel.build(in.build()
                .withScope("no such title", List.of("12"), List.of(), Optional.empty())
                .withMatchRefs(Map.of(session.id(), refs(true, false)), Map.of()));
        List<TaskNode> hiddenLooseTask = TaskTreeModel.build(new In().project(DRYDOCK).build()
                .withScope("no such title", List.of("12"), List.of(), Optional.empty())
                .withMatchRefs(Map.of(), Map.of(DRYDOCK,
                        List.of(new SearchRefs.LooseTaskRefs("other title", refs(true, false))))));

        assertTrue(hiddenSession.isEmpty());
        assertTrue(hiddenLooseTask.isEmpty());
    }

    @Test
    void listingAndSessionReferencesDoNotCombineAcrossItems() {
        In in = new In().project(DRYDOCK);
        in.pullRequestContainers.add(DRYDOCK);
        in.pullRequests.put(DRYDOCK, new PullRequestListing.Listed(List.of(
                pullRequest(12, "PR listing", "feature/one", false))));
        ManagedAgentSession session = session("Issue only", DRYDOCK);
        in.sessions.add(session);

        List<TaskNode> nodes = TaskTreeModel.build(in.build()
                .withScope("", List.of("12"), List.of("5"), Optional.empty())
                .withMatchRefs(Map.of(session.id(), refs(false, true)), Map.of()));

        assertTrue(nodes.isEmpty(), "a PR listing hit cannot combine with an issue on a different item");
    }

    @Test
    void scopePreservesReferenceMaps() {
        ManagedAgentSession session = session("A", DRYDOCK);
        Map<ManagedSessionId, SearchRefs.ItemRefs> sessions = Map.of(session.id(), refs(true, false));
        Map<Path, List<SearchRefs.LooseTaskRefs>> loose = Map.of(DRYDOCK,
                List.of(new SearchRefs.LooseTaskRefs("task", refs(false, true))));
        TaskTreeModel.Inputs scoped = new In().project(DRYDOCK).build()
                .withMatchRefs(sessions, loose).withScope("title", List.of("12"), List.of(), Optional.empty());

        assertEquals(sessions, scoped.sessionRefs());
        assertEquals(loose, scoped.looseTaskRefsByMainRoot());
    }

    // ---- the Branches section ----------------------------------------------

    /** A catalog the way the gather merges it: free, held and remote branches, locals first. */
    private static BranchCatalog catalog(BranchRef... refs) {
        return new BranchCatalog(List.of(refs), List.of("origin"));
    }

    private static List<TaskNode> branchNodes(ProjectRow row) {
        return section(row, SectionKind.BRANCHES).orElseThrow().children();
    }

    private static List<String> branchNames(ProjectRow row) {
        return branchNodes(row).stream().map(node -> ((BranchRow) node).branch().name()).toList();
    }

    @Test
    void theBranchesSectionListsEveryBranchWithItsOccupancy() {
        In in = new In().project(DRYDOCK)
                .catalog(BranchRef.local("main"),
                        new BranchRef("feature/x", false, Optional.of(Path.of("/wt/drydock--x").toAbsolutePath()), false, false),
                        BranchRef.remote("origin/feature/y"));

        ProjectRow project = projectRow(TaskTreeModel.build(in.build()), DRYDOCK);
        List<TaskNode> rows = branchNodes(project);

        assertEquals(List.of("main", "feature/x", "origin/feature/y"), branchNames(project));
        BranchRow held = rows.stream().map(BranchRow.class::cast)
                .filter(row -> row.branch().name().equals("feature/x")).findFirst().orElseThrow();
        assertTrue(held.held(), "a branch a worktree holds is shown held");
        assertEquals("feature/x", held.worktreeBranch());
        BranchRow remote = rows.stream().map(BranchRow.class::cast)
                .filter(row -> row.branch().remote()).findFirst().orElseThrow();
        assertFalse(remote.held());
        assertEquals("feature/y", remote.worktreeBranch(), "a remote branch's worktree branch drops the prefix");
    }

    @Test
    void theBranchesSectionNarrowsWithTheSearchFilter() {
        In in = new In().project(DRYDOCK)
                .catalog(BranchRef.local("main"), BranchRef.local("feature/login"),
                        BranchRef.remote("origin/feature/login"));
        in.filter = "login";

        assertEquals(List.of("feature/login", "origin/feature/login"),
                branchNames(projectRow(TaskTreeModel.build(in.build()), DRYDOCK)));
    }

    @Test
    void theBranchesSectionShowsLoadingUntilTheListingArrivesAndOmitsAnEmptyOne() {
        In loading = new In().project(DRYDOCK);
        loading.branches.remove(DRYDOCK);
        assertEquals(List.of("Loading branches…"),
                branchNodes(projectRow(TaskTreeModel.build(loading.build()), DRYDOCK)).stream()
                        .map(node -> ((TaskNode.Deferred) node).message()).toList());

        In empty = new In().project(DRYDOCK).catalog();
        assertTrue(section(projectRow(TaskTreeModel.build(empty.build()), DRYDOCK), SectionKind.BRANCHES).isEmpty(),
                "an empty listing shows no section, the same rule the worktree listing follows");
    }

    @Test
    void aBranchFilterMatchingNothingOmitsTheSection() {
        In in = new In().project(DRYDOCK).current(DRYDOCK, DRYDOCK)
                .catalog(BranchRef.local("main"), BranchRef.remote("origin/feature/login"));
        in.filter = "nothing-matches";

        ProjectRow row = projectRow(TaskTreeModel.build(in.build()), DRYDOCK);
        assertTrue(section(row, SectionKind.BRANCHES).isEmpty());
    }

    @Test
    void prSubgroupsAppearInOrderFollowedByLazyAllFolder() {
        In in = new In().project(BTRACE);
        PrGroup prof = new PrGroup("pg-1", "Profiling", "comp: profiling");
        PrGroup ci = new PrGroup("pg-2", "CI", "comp: ci");
        in.prGroups.put(BTRACE, List.of(
                new PrGroups.Listing(prof, Optional.empty()),
                new PrGroups.Listing(ci, Optional.empty())));

        Section prs = section(projectRow(TaskTreeModel.build(in.build()), BTRACE), SectionKind.PULL_REQUESTS)
                .orElseThrow();
        assertEquals(3, prs.children().size());
        PrGroupRow first = assertInstanceOf(PrGroupRow.class, prs.children().get(0));
        PrGroupRow second = assertInstanceOf(PrGroupRow.class, prs.children().get(1));
        AllPullRequestsRow all = assertInstanceOf(AllPullRequestsRow.class, prs.children().get(2));
        assertEquals("Profiling", first.group().name());
        assertEquals("CI", second.group().name());
        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NOT_LOADED)), first.children());
        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NOT_LOADED)), second.children());
        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NOT_LOADED)), all.children());

        in.pendingPrGroups.add(new ListingExpansionTracker.GroupKey(BTRACE, "pg-1"));
        in.pendingAllPullRequests.add(BTRACE);
        prs = section(projectRow(TaskTreeModel.build(in.build()), BTRACE), SectionKind.PULL_REQUESTS).orElseThrow();
        assertEquals(List.of(new TaskNode.Deferred(TaskTreeModel.LOADING_PULL_REQUESTS)),
                assertInstanceOf(PrGroupRow.class, prs.children().get(0)).children());
        assertEquals(List.of(new TaskNode.Deferred(TaskTreeModel.LOADING_PULL_REQUESTS)),
                assertInstanceOf(AllPullRequestsRow.class, prs.children().get(2)).children());
    }

    @Test
    void prSubgroupsDeduplicateWorktreesHideDraftsSortNewestFirstAndShowEmptyOrFailed() {
        In in = new In().project(BTRACE);
        in.pullRequestDedupWorktrees.put(BTRACE, List.of(
                linked(Path.of("/wt/checked-out").toAbsolutePath(), "feat/held")));
        PrGroup prof = new PrGroup("pg-1", "Profiling", "comp: profiling");
        PrGroup empty = new PrGroup("pg-2", "Empty", "comp: none");
        PrGroup broken = new PrGroup("pg-3", "Broken", "comp: err");
        in.prGroups.put(BTRACE, List.of(
                new PrGroups.Listing(prof, Optional.of(new PullRequestListing.Listed(List.of(
                        new OpenPullRequest(10, "Older", "feat/older", "main", false, Optional.of("a"), Optional.empty()),
                        new OpenPullRequest(12, "Draft", "feat/draft", "main", true, Optional.of("a"), Optional.empty()),
                        new OpenPullRequest(13, "Held", "feat/held", "main", false, Optional.of("a"), Optional.empty()),
                        new OpenPullRequest(15, "Newer", "feat/newer", "main", false, Optional.of("b"), Optional.empty()))))),
                new PrGroups.Listing(empty, Optional.of(new PullRequestListing.Listed(List.of()))),
                new PrGroups.Listing(broken, Optional.of(new PullRequestListing.Failed("rate limited")))));
        in.pullRequests.put(BTRACE, new PullRequestListing.Listed(List.of()));

        Section prs = section(projectRow(TaskTreeModel.build(in.build()), BTRACE), SectionKind.PULL_REQUESTS)
                .orElseThrow();
        PrGroupRow profRow = assertInstanceOf(PrGroupRow.class, prs.children().get(0));
        assertEquals(List.of(15, 10), profRow.children().stream()
                .map(node -> ((PullRequestRow) node).pullRequest().number()).toList());
        PrGroupRow emptyRow = assertInstanceOf(PrGroupRow.class, prs.children().get(1));
        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NO_PULL_REQUESTS)), emptyRow.children());
        PrGroupRow brokenRow = assertInstanceOf(PrGroupRow.class, prs.children().get(2));
        assertEquals(List.of(new TaskNode.ListProblem("PR group \"Broken\": rate limited")), brokenRow.children());
        AllPullRequestsRow allRow = assertInstanceOf(AllPullRequestsRow.class, prs.children().get(3));
        assertEquals(List.of(new TaskNode.Placeholder(TaskTreeModel.NO_PULL_REQUESTS)), allRow.children());
    }

    @Test
    void searchFilterMatchesPrGroupNameNarrowsRowsAndDropsUnmatchedUnloadedFolders() {
        In in = new In().project(BTRACE);
        PrGroup prof = new PrGroup("pg-1", "Profiling", "comp: profiling");
        PrGroup ci = new PrGroup("pg-2", "CI", "comp: ci");
        in.prGroups.put(BTRACE, List.of(
                new PrGroups.Listing(prof, Optional.of(new PullRequestListing.Listed(List.of(
                        new OpenPullRequest(21, "Alloc fix", "fix/alloc", "main", false, Optional.of("jb"), Optional.empty()),
                        new OpenPullRequest(22, "Other change", "feat/other", "main", false, Optional.of("jb"), Optional.empty()))))),
                new PrGroups.Listing(ci, Optional.empty())));

        // Matching a PR title keeps only the matching PR and drops unloaded non-matching CI & All.
        in.filter = "alloc";
        Section prs = section(projectRow(TaskTreeModel.build(in.build()), BTRACE), SectionKind.PULL_REQUESTS)
                .orElseThrow();
        assertEquals(1, prs.children().size());
        PrGroupRow matched = assertInstanceOf(PrGroupRow.class, prs.children().get(0));
        assertEquals(List.of(21), matched.children().stream()
                .map(node -> ((PullRequestRow) node).pullRequest().number()).toList());

        // Matching a subgroup's name keeps the whole subgroup even when unloaded.
        in.filter = "ci";
        prs = section(projectRow(TaskTreeModel.build(in.build()), BTRACE), SectionKind.PULL_REQUESTS).orElseThrow();
        assertEquals(1, prs.children().size());
        assertEquals("CI", assertInstanceOf(PrGroupRow.class, prs.children().get(0)).group().name());

        // Matching nothing drops the entire project (no unloaded husk survives).
        in.filter = "nothing-matches";
        assertTrue(projectRoots(TaskTreeModel.build(in.build())).isEmpty());

        // pr: terms match inside PR subgroups.
        in.filter = "";
        in.prTerms.add("22");
        prs = section(projectRow(TaskTreeModel.build(in.build()), BTRACE), SectionKind.PULL_REQUESTS).orElseThrow();
        assertEquals(1, prs.children().size());
        assertEquals(List.of(22), assertInstanceOf(PrGroupRow.class, prs.children().get(0)).children().stream()
                .map(node -> ((PullRequestRow) node).pullRequest().number()).toList());
    }
}
