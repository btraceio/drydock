package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitState;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PullRequestTarget;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionWorkspace;
import app.drydock.domain.WorkspaceBoxBinding;
import app.drydock.git.BranchRef;
import app.drydock.git.GhCliService;
import app.drydock.git.GhCliService.OpenIssue;
import app.drydock.git.JiraIssue;
import app.drydock.git.GhCliService.OpenPullRequest;
import app.drydock.intellij.tasks.TaskNode.GitHubNode;
import app.drydock.intellij.tasks.TaskNode.IdleWorktree;
import app.drydock.intellij.tasks.TaskNode.IssueRow;
import app.drydock.intellij.tasks.TaskNode.JiraGroupRow;
import app.drydock.intellij.tasks.TaskNode.JiraIssueRow;
import app.drydock.intellij.tasks.TaskNode.JiraNode;
import app.drydock.intellij.tasks.TaskNode.ProjectRow;
import app.drydock.intellij.tasks.TaskNode.PullRequestRow;
import app.drydock.intellij.tasks.TaskNode.Section;
import app.drydock.intellij.tasks.TaskNode.SectionKind;
import app.drydock.intellij.tasks.TaskNode.TaskRow;
import app.drydock.intellij.tasks.TaskNode.WorktreeGroup;
import app.drydock.projects.SharedProject;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure layout of the tree's context menu: {@link TaskMenu#sections} with
 * injected {@link TaskMenu.MenuFacts} — order per node kind, no empty
 * section, destructive items last, and no entry that would only go to the
 * destination the user is already in. Never touches the plugin service or
 * the registry; {@code factsFor} is not called here.
 */
class TaskMenuTest {

    private static final Path ROOT = Path.of("/work/profiling-backend").toAbsolutePath();
    private static final Path WORKTREE = Path.of("/work/profiling-backend-fix").toAbsolutePath();
    private static final Instant NOW = Instant.parse("2026-10-20T17:00:00Z");

    private static final TaskMenu.MenuFacts TRANSFER = new TaskMenu.MenuFacts(true, false);
    private static final TaskMenu.MenuFacts NO_TRANSFER = new TaskMenu.MenuFacts(false, false);
    private static final TaskMenu.MenuFacts JIRA = new TaskMenu.MenuFacts(false, true);
    /** The facts of an ALIVE-detached workspace-box row: the remote Stop. */
    private static final TaskMenu.MenuFacts REMOTE_STOP = new TaskMenu.MenuFacts(false, false, false, true);

    private static TaskRow task(boolean running, TaskPlacement placement) {
        ManagedAgentSession session = new ManagedAgentSession.Builder(
                ManagedSessionId.newId(), RepositoryId.newId(), "Fix allocation profile",
                AgentBinding.unlaunched(AgentKind.CLAUDE, SessionMode.WRITES),
                SessionWorkspace.inRepository(WORKTREE), NOW)
                .build();
        return new TaskRow(session, Optional.empty(), running, Optional.of("fix-allocation-profile"),
                placement, false, false, false);
    }

    /** The same row carrying a branch pull request; {@code url} is what gh reported for its page. */
    private static TaskRow rowWithPullRequest(TaskRow row, Optional<String> url) {
        return new TaskRow(row.session(), row.activity(), row.running(), row.branch(), row.placement(),
                row.readOnly(), row.folderMissing(), row.resumable(),
                Optional.of(new GhCliService.BranchPullRequest(9,
                        GhCliService.PrInfo.PrLifecycle.OPEN, false, "fix-allocation-profile",
                        "Fix allocation profile", url)));
    }

    /** The same row with an explicitly associated target pull request; {@code url} is its page. */
    private static TaskRow rowWithTarget(TaskRow row, String url) {
        return new TaskRow(row.session().toBuilder()
                .targetPullRequest(Optional.of(PullRequestTarget.fromUrl(url))).build(),
                row.activity(), row.running(), row.branch(), row.placement(),
                row.readOnly(), row.folderMissing(), row.resumable());
    }

    /** A row targeting one PR whose working branch carries another; both pages go into the entry. */
    private static TaskRow rowWithBranchPr(TaskRow row, int number, String url) {
        return new TaskRow(row.session(), row.activity(), row.running(), row.branch(), row.placement(),
                row.readOnly(), row.folderMissing(), row.resumable(),
                Optional.of(new GhCliService.BranchPullRequest(number,
                        GhCliService.PrInfo.PrLifecycle.OPEN, false, "pr-" + number,
                        "Another pull request", Optional.ofNullable(url))));
    }

    private static IdleWorktree worktree(boolean locked, boolean open) {
        return new IdleWorktree(WORKTREE, "fix-allocation-profile", Optional.empty(), locked, open);
    }

    private static ProjectRow project(IdleWorktree... inactive) {
        return new ProjectRow(SharedProject.local(RepositoryId.newId(), ROOT, "profiling-backend", NOW),
                false, false, List.of(), List.of(inactive), 0);
    }

    private static IssueRow issue(Optional<String> url) {
        return new IssueRow(ROOT, new OpenIssue(42, "Fix allocation profile", url, List.of(), List.of(),
                Optional.of(NOW)));
    }

    private static JiraIssueRow jiraIssue() {
        return new JiraIssueRow(ROOT, new JiraIssue("PROJ-123", "Fix allocation profile",
                "https://acme.atlassian.net/browse/PROJ-123", List.of(), Optional.of(NOW)));
    }

    private static PullRequestRow pullRequest(Optional<String> url) {
        return new PullRequestRow(ROOT, new OpenPullRequest(40, "Speed up the flaky suite",
                "pr-40", "main", false, Optional.of("reviewer"), url));
    }

    private static List<List<TaskMenu.Item>> sectionsOf(TaskNode lead) {
        return TaskMenu.sections(lead, List.of(), NO_TRANSFER);
    }

    /** The facts of a session row whose tasks mirror one GitHub issue and one Jira ticket. */
    private static final TaskMenu.MenuFacts SESSION_LINKS = new TaskMenu.MenuFacts(false, false, false, false,
            List.of(), List.of("https://github.com/o/r/issues/12"),
            List.of("https://acme.atlassian.net/browse/PROJ-7"));

    @Test
    void aSessionRowWithAttachedLinksOffersTheSplitEntriesBeforeCleanup() {
        // The link section: the project's window always offered (its action
        // hides itself when the gate fails), each link entry following its
        // own list.
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.RESUME),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.OPEN_GITHUB_TICKETS, TaskMenu.Item.OPEN_JIRA_TICKETS),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                TaskMenu.sections(task(false, new TaskPlacement.Idle(true)), List.of(), SESSION_LINKS));
        // Every list empty: only the project window remains, never an empty
        // section, and the combined Open in GitHub/Jira entries stay out.
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.RESUME),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                sectionsOf(task(false, new TaskPlacement.Idle(true))));
    }

    @Test
    void aSessionRowWithPullRequestsOffersThePullRequestEntry() {
        TaskMenu.MenuFacts facts = new TaskMenu.MenuFacts(false, false, false, false,
                List.of("https://github.com/o/r/pull/9"), List.of(), List.of());
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.RESUME),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.OPEN_PULL_REQUEST),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                TaskMenu.sections(task(false, new TaskPlacement.Idle(true)), List.of(), facts));
    }

    @Test
    void aRunningTaskRowWithAttachedLinksOffersThemBeforeCleanup() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.REVIEW_CHANGES),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.OPEN_JIRA_TICKETS),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DEACTIVATE_AND_CLOSE, TaskMenu.Item.DONE_WITH_TASK)),
                TaskMenu.sections(task(true, new TaskPlacement.ThisWindow()), List.of(),
                        new TaskMenu.MenuFacts(false, false, false, false,
                                List.of(), List.of(), List.of("https://acme.atlassian.net/browse/PROJ-7"))));
    }

    @Test
    void aSessionRowsLinksSplitByKind() {
        // The pull-request list: the target PR first, then the branch PR
        // when it is a different one; the same PR under two spellings is one
        // entry. The GitHub and Jira lists take the mirrors of the session's
        // tasks, each kind to its own entry.
        TaskRow row = task(false, new TaskPlacement.Idle(true));
        TaskRow withTarget = rowWithTarget(row, "https://github.com/o/r/pull/9");
        assertEquals(List.of("https://github.com/o/r/pull/9"), TaskMenu.prUrlsOf(withTarget));
        assertEquals(List.of("https://github.com/o/r/pull/9", "https://github.com/o/r/pull/11"),
                TaskMenu.prUrlsOf(rowWithBranchPr(withTarget, 11, "https://github.com/o/r/pull/11")));
        // The branch PR duplicating the target under a different spelling.
        assertEquals(List.of("https://github.com/o/r/pull/9"),
                TaskMenu.prUrlsOf(rowWithBranchPr(withTarget, 9, "https://github.com/o/r/pull/9/")));
        // A branch PR with no page address contributes nothing.
        assertEquals(List.of("https://github.com/o/r/pull/9"),
                TaskMenu.prUrlsOf(rowWithBranchPr(withTarget, 12, null)));
        // The mirrors split by kind; unclassifiable addresses stay out.
        List<String> mirrors = List.of("https://github.com/o/r/issues/12",
                "https://acme.atlassian.net/browse/PROJ-7", "https://example.org/whatever");
        assertEquals(List.of("https://github.com/o/r/issues/12"), TaskMenu.githubIssuesOf(mirrors));
        assertEquals(List.of("https://acme.atlassian.net/browse/PROJ-7"), TaskMenu.jiraTicketsOf(mirrors));
        // No pull request, no mirrors: nothing to offer.
        assertTrue(TaskMenu.prUrlsOf(row).isEmpty());
        assertTrue(TaskMenu.githubIssuesOf(List.of()).isEmpty());
        assertTrue(TaskMenu.jiraTicketsOf(List.of()).isEmpty());
    }

    @Test
    void sessionLinkLabelsNameTheirTargets() {
        assertEquals("PR #9", TaskMenu.pullRequestLabel("https://github.com/o/r/pull/9"));
        assertEquals("https://github.com/o/r/pull/9/files",
                TaskMenu.pullRequestLabel("https://github.com/o/r/pull/9/files"));
        assertEquals("GitHub Issue #12", TaskMenu.githubIssueLabel("https://github.com/o/r/issues/12"));
        assertEquals("Jira PROJ-7", TaskMenu.jiraTicketLabel("https://acme.atlassian.net/browse/PROJ-7"));
    }

    @Test
    void issueAndPullRequestRowsKeepTheirOwnUrlAsTheGithubLink() {
        assertEquals(List.of("https://github.com/o/r/issues/42"),
                TaskMenu.githubUrlsOf(issue(Optional.of("https://github.com/o/r/issues/42"))));
        assertEquals(List.of("https://github.com/o/r/pull/40"),
                TaskMenu.githubUrlsOf(pullRequest(Optional.of("https://github.com/o/r/pull/40"))));
        assertEquals(List.of("https://acme.atlassian.net/browse/PROJ-123"),
                TaskMenu.jiraUrlsOf(jiraIssue()));
        assertEquals(List.of(), TaskMenu.jiraUrlsOf(issue(Optional.empty())));
    }

    @Test
    void runningTaskShownElsewhereGetsEveryConditionalItem() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.REVIEW_CHANGES, TaskMenu.Item.TRANSFER_TO),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DEACTIVATE_AND_CLOSE, TaskMenu.Item.DONE_WITH_TASK)),
                TaskMenu.sections(task(true, new TaskPlacement.OwnWindow()), List.of(), TRANSFER));
    }

    @Test
    void runningTaskInAnotherProjectWindowGetsShowHereButNotItsOwnClose() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.REVIEW_CHANGES),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                sectionsOf(task(true, new TaskPlacement.OtherWindow("profiling-rt"))));
    }

    @Test
    void runningTaskHostedHereHasNoShowHereAndNoOwnWindowClose() {
        // The console is already here, and this window is another project's —
        // closing it would close what the user is working in.
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.REVIEW_CHANGES),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                sectionsOf(task(true, new TaskPlacement.Here())));
    }

    @Test
    void runningTaskInThisWindowsWorktreeOffersItsOwnClose() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.REVIEW_CHANGES),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DEACTIVATE_AND_CLOSE, TaskMenu.Item.DONE_WITH_TASK)),
                sectionsOf(task(true, new TaskPlacement.ThisWindow())));
    }

    @Test
    void runningTaskWithNoWindowGetsNeitherShowHereNorItsOwnClose() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.REVIEW_CHANGES),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                sectionsOf(task(true, new TaskPlacement.NotShown())));
    }

    @Test
    void transferFollowsTheInjectedFactsOnly() {
        TaskRow row = task(true, new TaskPlacement.ThisWindow());
        assertTrue(TaskMenu.sections(row, List.of(), TRANSFER).get(1)
                .contains(TaskMenu.Item.TRANSFER_TO));
        assertTrue(TaskMenu.sections(row, List.of(), NO_TRANSFER).stream()
                .noneMatch(section -> section.contains(TaskMenu.Item.TRANSFER_TO)));
    }

    @Test
    void idleTaskOfAnotherWorktreeOffersItsOwnWindow() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.RESUME, TaskMenu.Item.RESUME_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                sectionsOf(task(false, new TaskPlacement.Idle(false))));
    }

    @Test
    void idleTaskOfThisWindowsWorktreeAlsoOffersItsOwnWindow() {
        // Keep the explicit own-window action available even when it targets this window.
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.RESUME),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                sectionsOf(task(false, new TaskPlacement.Idle(true))));
    }

    @Test
    void anIdleRemoteRowWithTheAliveFactGainsTheStopBesideItsResume() {
        // The restart scenario (review R3 defect 1): the row runs nowhere in
        // this IDE but its box-bound agent is ALIVE — the menu keeps the
        // honest Resume and adds the Stop ahead of it, routed to the same
        // remote Deactivate the strip and the tab use, so the live agent is
        // never stranded behind a Resume-only menu.
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.RESUME, TaskMenu.Item.RESUME_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                TaskMenu.sections(task(false, new TaskPlacement.Idle(false)), List.of(), REMOTE_STOP));
        // This window's own worktree keeps its plain Resume line; the Stop
        // joins the same section.
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.RESUME),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                TaskMenu.sections(task(false, new TaskPlacement.Idle(true)), List.of(), REMOTE_STOP));
    }

    @Test
    void theRemoteStopFactChangesNoOtherRowsMenu() {
        // Only an idle task row carries the Stop; every other row — and every
        // running task, whose menu already has it — keeps its byte-identical
        // list under the same facts.
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.REVIEW_CHANGES),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                TaskMenu.sections(task(true, new TaskPlacement.Here()), List.of(), REMOTE_STOP));
        List<TaskNode> rows = List.of(
                issue(Optional.empty()),
                jiraIssue(),
                pullRequest(Optional.empty()),
                worktree(false, false),
                project(worktree(false, false)),
                new TaskNode.StaleWorktrees(List.of(worktree(false, false))),
                new WorktreeGroup(WORKTREE, "fix-allocation-profile",
                        List.of(task(false, new TaskPlacement.Idle(false)))),
                new Section(SectionKind.ISSUES, List.of(issue(Optional.empty()))));
        for (TaskNode row : rows) {
            assertEquals(TaskMenu.sections(row, List.of(), NO_TRANSFER),
                    TaskMenu.sections(row, List.of(), REMOTE_STOP),
                    "the Stop fact must not touch this row: " + row.getClass().getSimpleName());
        }
    }

    @Test
    void aLocalIdleRowWithoutTheFactKeepsItsExactPreRemoteMenu() {
        // Every legacy MenuFacts shape carries no remote Stop, so a local
        // idle row's menu is the byte-identical pre-remote list — the fact
        // is computed from the row's own box binding and liveness, never
        // defaulted on.
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.RESUME, TaskMenu.Item.RESUME_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                TaskMenu.sections(task(false, new TaskPlacement.Idle(false)), List.of(), NO_TRANSFER));
        assertFalse(TaskMenu.sections(task(false, new TaskPlacement.Idle(false)), List.of(), NO_TRANSFER)
                .stream().anyMatch(section -> section.contains(TaskMenu.Item.DEACTIVATE)));
    }

    @Test
    void aFreeBranchRowOffersWorktreeOnBranchSubBranchAndNoRemove() {
        TaskNode.BranchRow free = new TaskNode.BranchRow(ROOT,
                BranchRef.local("feature/login"), "feature/login");

        assertEquals(List.of(
                List.of(TaskMenu.Item.NEW_TASK_ON_BRANCH, TaskMenu.Item.NEW_TASK_ON_BRANCH_OWN_WINDOW),
                List.of(TaskMenu.Item.START_SUB_BRANCH)),
                sectionsOf(free));
    }

    @Test
    void aHeldBranchRowMirrorsItsWorktreeAndOffersTheSubBranch() {
        TaskNode.BranchRow held = new TaskNode.BranchRow(ROOT,
                new BranchRef("feature/login", false, Optional.of(WORKTREE), false, false), "feature/login");

        assertEquals(List.of(
                List.of(TaskMenu.Item.NEW_TASK),
                List.of(TaskMenu.Item.START_SUB_BRANCH)),
                sectionsOf(held));
    }

    @Test
    void pullRequestRowOffersTheWorkbenchNewTaskThenGitHub() {
        // The PR is reviewed from its workbench, whose Review menu asks for an agent review;
        // New Task starts a task on the PR's checked-out branch instead.
        assertEquals(List.of(
                List.of(TaskMenu.Item.OPEN_IN_WORKBENCH),
                List.of(TaskMenu.Item.NEW_TASK),
                List.of(TaskMenu.Item.OPEN_IN_GITHUB)),
                sectionsOf(pullRequest(Optional.of("https://github.com/DataDog/profiling-backend/pull/40"))));
        // No URL, no last section: never an empty one.
        assertEquals(List.of(List.of(TaskMenu.Item.OPEN_IN_WORKBENCH), List.of(TaskMenu.Item.NEW_TASK)),
                sectionsOf(pullRequest(Optional.empty())));
    }

    @Test
    void issueRowOffersTendImplementTriageThenGitHubSettings() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.TEND_TO_ISSUE, TaskMenu.Item.IMPLEMENT, TaskMenu.Item.TRIAGE),
                List.of(TaskMenu.Item.OPEN_IN_GITHUB),
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS)),
                sectionsOf(issue(Optional.of("https://github.com/DataDog/profiling-backend/issues/42"))));
        assertEquals(List.of(
                List.of(TaskMenu.Item.TEND_TO_ISSUE, TaskMenu.Item.IMPLEMENT, TaskMenu.Item.TRIAGE),
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS)),
                sectionsOf(issue(Optional.empty())));
    }

    @Test
    void jiraRowOffersTendImplementTriageThenOpenInJiraAndSettings() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.TEND_TO_ISSUE, TaskMenu.Item.IMPLEMENT, TaskMenu.Item.TRIAGE),
                List.of(TaskMenu.Item.OPEN_IN_JIRA),
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS)),
                sectionsOf(jiraIssue()));
    }

    @Test
    void backlogActionsBelongToGitHubAndIndividualJiraGroups() {
        JiraGroupRow group = new JiraGroupRow(ROOT,
                new JiraGroup("g-1", "Sprint", "project = DRY"), List.of(jiraIssue()));
        List<TaskMenu.Item> backlog = List.of(TaskMenu.Item.PROCESS_BACKLOG, TaskMenu.Item.CANCEL_BACKLOG);
        assertEquals(List.of(backlog,
                List.of(TaskMenu.Item.EDIT_JIRA_GROUP),
                List.of(TaskMenu.Item.REFRESH),
                List.of(TaskMenu.Item.DELETE_JIRA_GROUP)), sectionsOf(group));
        assertTrue(sectionsOf(new GitHubNode(ROOT, List.of(issue(Optional.empty())))).contains(backlog));
        assertFalse(sectionsOf(new JiraNode(ROOT, List.of(group))).contains(backlog));
    }

    @Test
    void addJiraGroupIsOfferedOnlyWhenTheFactsSayJiraIsEnabled() {
        TaskNode issues = new Section(SectionKind.ISSUES, List.of(issue(Optional.empty())));
        assertEquals(List.of(
                List.of(TaskMenu.Item.ADD_JIRA_GROUP, TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.REFRESH)),
                TaskMenu.sections(issues, List.of(), JIRA));
        // Disabled Jira: the old menu, Add would only ever fetch nothing.
        assertEquals(List.of(
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.REFRESH)),
                sectionsOf(issues));
        assertEquals(List.of(
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.NEW_TASK_IN_MAIN),
                List.of(TaskMenu.Item.OPEN_MAIN_CHECKOUT, TaskMenu.Item.FOCUS_PROJECT, TaskMenu.Item.REFRESH),
                List.of(TaskMenu.Item.ADD_JIRA_GROUP, TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.CLEANUP_MERGED_TASKS),
                List.of(TaskMenu.Item.REMOVE_FROM_DRYDOCK)),
                TaskMenu.sections(project(), List.of(), JIRA));
    }

    @Test
    void idleWorktreeOffersRemoveOnlyWhenItIsNeitherLockedNorOpen() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.QUICK_REVIEW, TaskMenu.Item.REVIEW, TaskMenu.Item.REVIEW_IN_SPHINX),
                List.of(TaskMenu.Item.REMOVE_WORKTREE)),
                sectionsOf(worktree(false, false)));
        assertEquals(List.of(List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.QUICK_REVIEW, TaskMenu.Item.REVIEW, TaskMenu.Item.REVIEW_IN_SPHINX)),
                sectionsOf(worktree(true, false)));
        assertEquals(List.of(List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.QUICK_REVIEW, TaskMenu.Item.REVIEW, TaskMenu.Item.REVIEW_IN_SPHINX)),
                sectionsOf(worktree(false, true)));
    }

    @Test
    void staleWorktreesRowOffersOnlyItsOwnRemoval() {
        assertEquals(List.of(List.of(TaskMenu.Item.REMOVE_STALE_WORKTREES)),
                sectionsOf(new TaskNode.StaleWorktrees(List.of(worktree(false, false)))));
    }

    @Test
    void worktreeGroupRowOffersOnlyANewTask() {
        assertEquals(List.of(List.of(TaskMenu.Item.NEW_TASK)),
                sectionsOf(new WorktreeGroup(WORKTREE, "fix-allocation-profile",
                        List.of(task(false, new TaskPlacement.Idle(false))))));
    }

    @Test
    void listingSectionsOfferRefreshAndSettingsOthersNothing() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.REFRESH)),
                sectionsOf(new Section(SectionKind.ISSUES, List.of(issue(Optional.empty())))));
        assertEquals(List.of(
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.REFRESH)),
                sectionsOf(new Section(SectionKind.PULL_REQUESTS, List.of(pullRequest(Optional.empty())))));
        assertEquals(List.of(List.of(TaskMenu.Item.CLEANUP_DONE_SESSIONS)),
                sectionsOf(new Section(SectionKind.SESSIONS, List.of(
                        task(true, new TaskPlacement.ThisWindow())))));
        assertEquals(List.of(), sectionsOf(new Section(SectionKind.WORKTREES, List.of(worktree(false, false)))));
    }

    @Test
    void sessionsSectionOffersOnlyItsBulkCleanup() {
        assertEquals(List.of(List.of(TaskMenu.Item.CLEANUP_DONE_SESSIONS)),
                sectionsOf(new Section(SectionKind.SESSIONS, List.of(
                        task(true, new TaskPlacement.ThisWindow())))));
    }

    @Test
    void projectRowOffersInactiveRemovalOnlyWhenOneApplies() {
        assertEquals(List.of(
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.NEW_TASK_IN_MAIN),
                List.of(TaskMenu.Item.OPEN_MAIN_CHECKOUT, TaskMenu.Item.FOCUS_PROJECT, TaskMenu.Item.REFRESH),
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.CLEANUP_MERGED_TASKS),
                List.of(TaskMenu.Item.REMOVE_INACTIVE_WORKTREES, TaskMenu.Item.REMOVE_FROM_DRYDOCK)),
                sectionsOf(project(worktree(false, false))));
        assertEquals(List.of(
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.NEW_TASK_IN_MAIN),
                List.of(TaskMenu.Item.OPEN_MAIN_CHECKOUT, TaskMenu.Item.FOCUS_PROJECT, TaskMenu.Item.REFRESH),
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.CLEANUP_MERGED_TASKS),
                List.of(TaskMenu.Item.REMOVE_FROM_DRYDOCK)),
                sectionsOf(project(worktree(true, false))));
        assertEquals(List.of(
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.NEW_TASK_IN_MAIN),
                List.of(TaskMenu.Item.OPEN_MAIN_CHECKOUT, TaskMenu.Item.FOCUS_PROJECT, TaskMenu.Item.REFRESH),
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.CLEANUP_MERGED_TASKS),
                List.of(TaskMenu.Item.REMOVE_FROM_DRYDOCK)),
                sectionsOf(project()));
    }

    @Test
    void multiSelectionActsOnTheWholeSelectionOnly() {
        assertEquals(List.of(List.of(TaskMenu.Item.REMOVE_WORKTREES)),
                TaskMenu.sections(worktree(false, false), List.of(worktree(false, false),
                        new IdleWorktree(ROOT, "main", Optional.empty(), false, false)), NO_TRANSFER));
        // A mixed or non-removable selection offers nothing, never a subset.
        assertEquals(List.of(), TaskMenu.sections(worktree(false, false), List.of(
                task(true, new TaskPlacement.ThisWindow()), worktree(false, false)), NO_TRANSFER));
        assertEquals(List.of(), TaskMenu.sections(worktree(false, false), List.of(
                worktree(false, false), worktree(true, false)), NO_TRANSFER));
        assertEquals(List.of(), TaskMenu.sections(task(true, new TaskPlacement.ThisWindow()), List.of(
                task(true, new TaskPlacement.ThisWindow()), task(false, new TaskPlacement.Idle(false))),
                NO_TRANSFER));
    }

    @Test
    void aSingleRowSelectionMatchesItsLead() {
        TaskRow row = task(false, new TaskPlacement.Idle(false));
        assertEquals(TaskMenu.sections(row, List.of(), NO_TRANSFER),
                TaskMenu.sections(null, List.of(row), NO_TRANSFER));
        assertEquals(TaskMenu.sections(row, List.of(), NO_TRANSFER),
                TaskMenu.sections(row, null, NO_TRANSFER));
    }

    @Test
    void anythingElseGetsNothing() {
        assertEquals(List.of(), sectionsOf(null));
        assertEquals(List.of(), sectionsOf(new TaskNode.Deferred("Loading…")));
        assertEquals(List.of(), sectionsOf(new TaskNode.ListProblem("unreadable")));
        assertEquals(List.of(), sectionsOf(new TaskNode.AddCurrentProject(ROOT, "profiling-backend")));
    }

    @Test
    void noSectionIsEverEmptyAndDestructiveItemsComeLast() {
        List<List<List<TaskMenu.Item>>> menus = List.of(
                sectionsOf(task(true, new TaskPlacement.OwnWindow())),
                sectionsOf(task(true, new TaskPlacement.NotShown())),
                sectionsOf(task(false, new TaskPlacement.Idle(false))),
                sectionsOf(pullRequest(Optional.empty())),
                sectionsOf(issue(Optional.empty())),
                sectionsOf(worktree(false, false)),
                sectionsOf(new TaskNode.StaleWorktrees(List.of(worktree(false, false)))),
                sectionsOf(project(worktree(false, false))));
        List<TaskMenu.Item> last = List.of(TaskMenu.Item.DONE_WITH_TASK, TaskMenu.Item.DONE_WITH_TASK,
                TaskMenu.Item.DONE_WITH_TASK, TaskMenu.Item.NEW_TASK, TaskMenu.Item.REPOSITORY_SETTINGS,
                TaskMenu.Item.REMOVE_WORKTREE, TaskMenu.Item.REMOVE_STALE_WORKTREES,
                TaskMenu.Item.REMOVE_FROM_DRYDOCK);
        assertEquals(last.size(), menus.size());
        for (int i = 0; i < menus.size(); i++) {
            List<List<TaskMenu.Item>> menu = menus.get(i);
            for (List<TaskMenu.Item> section : menu) {
                assertTrue(!section.isEmpty(), "an empty section leaked through");
            }
            List<TaskMenu.Item> closing = menu.get(menu.size() - 1);
            assertEquals(last.get(i), closing.get(closing.size() - 1), "destructive item must close the menu");
        }
    }

    @Test
    void urlOfReadsIssueAndPullRequestRowsOnly() {
        assertEquals(Optional.of("https://github.com/DataDog/profiling-backend/issues/42"),
                TaskMenu.urlOf(issue(Optional.of("https://github.com/DataDog/profiling-backend/issues/42"))));
        assertEquals(Optional.empty(), TaskMenu.urlOf(issue(Optional.empty())));
        assertEquals(Optional.empty(), TaskMenu.urlOf(worktree(false, false)));
        assertEquals(Optional.empty(), TaskMenu.urlOf(task(true, new TaskPlacement.ThisWindow())));
        assertEquals(Optional.empty(), TaskMenu.urlOf(null));
    }

    @Test
    void aMirroredIssueOffersItsTaskFirstAndAPlainOneDoesNot() {
        TaskMenu.MenuFacts mirrored = new TaskMenu.MenuFacts(false, false, true);
        assertEquals(List.of(
                List.of(TaskMenu.Item.TEND_TO_ISSUE, TaskMenu.Item.IMPLEMENT, TaskMenu.Item.TRIAGE),
                List.of(TaskMenu.Item.OPEN_MIRRORED_TASK, TaskMenu.Item.OPEN_IN_JIRA),
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS)),
                TaskMenu.sections(jiraIssue(), List.of(jiraIssue()), mirrored));
        IssueRow github = issue(Optional.of("https://github.com/DataDog/profiling-backend/issues/42"));
        assertEquals(List.of(TaskMenu.Item.OPEN_MIRRORED_TASK, TaskMenu.Item.OPEN_IN_GITHUB),
                TaskMenu.sections(github, List.of(github), mirrored).get(1));
        assertFalse(TaskMenu.sections(github, List.of(github), NO_TRANSFER).stream()
                .anyMatch(section -> section.contains(TaskMenu.Item.OPEN_MIRRORED_TASK)));
    }

    @Test
    void issueUrlOfNamesTheGitHubAndJiraPages() {
        assertEquals(Optional.of("https://acme.atlassian.net/browse/PROJ-123"), TaskMenu.issueUrlOf(jiraIssue()));
        assertEquals(Optional.of("https://github.com/DataDog/profiling-backend/issues/42"),
                TaskMenu.issueUrlOf(issue(Optional.of("https://github.com/DataDog/profiling-backend/issues/42"))));
        assertEquals(Optional.empty(), TaskMenu.issueUrlOf(pullRequest(Optional.of("https://github.com/o/r/pull/40"))));
        assertEquals(Optional.empty(), TaskMenu.issueUrlOf(null));
    }

    @Test
    void aConflictingPullRequestRowOffersResolveConflictsBesideTheWorkbench() {
        PullRequestRow conflicting = new PullRequestRow(ROOT, new OpenPullRequest(40, "Speed up the flaky suite",
                "pr-40", "main", false, Optional.of("reviewer"), Optional.empty(), true));
        assertEquals(List.of(List.of(TaskMenu.Item.OPEN_IN_WORKBENCH, TaskMenu.Item.RESOLVE_CONFLICTS),
                List.of(TaskMenu.Item.NEW_TASK)),
                sectionsOf(conflicting));
    }

    // ---- the cross-row jumps: navigation first, only when a target resolved ----

    /** Facts with every jump target resolved to non-null markers. */
    private static TaskMenu.MenuFacts jumps(Object task, Object pullRequest, Object session) {
        return new TaskMenu.MenuFacts(false, false, false, false,
                (app.drydock.tasks.TaskNode.DelayedTaskRow) task,
                (PullRequestRow) pullRequest, (TaskRow) session);
    }

    @Test
    void aPullRequestRowLeadsWithItsTaskAndSessionJumps() {
        TaskMenu.MenuFacts facts = jumps(newDelayedTaskRow(), pullRequest(Optional.empty()),
                task(false, new TaskPlacement.Here()));
        assertEquals(List.of(
                List.of(TaskMenu.Item.OPEN_IN_WORKBENCH),
                List.of(TaskMenu.Item.NEW_TASK),
                List.of(TaskMenu.Item.SHOW_TASK, TaskMenu.Item.SHOW_SESSION)),
                TaskMenu.sections(pullRequest(Optional.empty()), List.of(), facts));
    }

    @Test
    void aTaskRowLeadsWithItsPullRequestAndTaskJumpsWhenTheyResolved() {
        TaskMenu.MenuFacts facts = jumps(newDelayedTaskRow(), pullRequest(Optional.empty()), null);
        List<List<TaskMenu.Item>> withJumps = TaskMenu.sections(task(true, new TaskPlacement.Here()), List.of(), facts);
        assertEquals(List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW), withJumps.get(0),
                "the row's own primary action leads, never a reveal of another row");
        assertEquals(List.of(TaskMenu.Item.SHOW_PULL_REQUEST, TaskMenu.Item.SHOW_TASK), withJumps.get(4));
        // No resolved target, no jump section: today's menu shape, unchanged.
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.DEACTIVATE, TaskMenu.Item.REVIEW_CHANGES),
                List.of(TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                TaskMenu.sections(task(true, new TaskPlacement.Here()), List.of(), NO_TRANSFER));
    }

    @Test
    void anIdleTaskRowLeadsWithItsJumpsToo() {
        TaskMenu.MenuFacts facts = jumps(null, pullRequest(Optional.empty()), null);
        assertEquals(List.of(TaskMenu.Item.SHOW_PULL_REQUEST),
                TaskMenu.sections(task(false, new TaskPlacement.Here()), List.of(), facts).get(4));
    }

    @Test
    void anIssueRowAddsTheShowTaskJumpBesideTheMirroredTaskOpen() {
        TaskMenu.MenuFacts facts = new TaskMenu.MenuFacts(false, false, true, false, newDelayedTaskRow(), null, null);
        IssueRow github = issue(Optional.of("https://github.com/DataDog/profiling-backend/issues/42"));
        assertEquals(List.of(TaskMenu.Item.SHOW_TASK, TaskMenu.Item.OPEN_MIRRORED_TASK, TaskMenu.Item.OPEN_IN_GITHUB),
                TaskMenu.sections(github, List.of(), facts).get(1));
    }

    /** A minimal delayed-task row for the facts' showTask target; its fields are never read here. */
    private static app.drydock.tasks.TaskNode.DelayedTaskRow newDelayedTaskRow() {
        return new app.drydock.tasks.TaskNode.DelayedTaskRow(
                new app.drydock.tasks.TaskState.TaskView(app.drydock.tasks.TaskId.of("fix-alloc-k3f9"),
                        app.drydock.tasks.TaskState.Presentation.READY, List.of(), List.of()),
                "Fix allocation profile", RepositoryId.newId(), Optional.empty(), false, List.of());
    }

    // -- babysitting ------------------------------------------------------

    /** The same row with its part in a babysitting engagement. */
    private static TaskRow withBabysit(TaskRow row, SessionBabysit part) {
        return new TaskRow(row.session(), row.activity(), row.running(), row.branch(), row.placement(),
                row.readOnly(), row.folderMissing(), row.resumable(), row.branchPullRequest(), Optional.of(part));
    }

    /** The same row carrying a branch pull request in {@code state}. */
    private static TaskRow withBranchPr(TaskRow row, GhCliService.PrInfo.PrLifecycle state, String head) {
        return new TaskRow(row.session(), row.activity(), row.running(), row.branch(), row.placement(),
                row.readOnly(), row.folderMissing(), row.resumable(),
                Optional.of(new GhCliService.BranchPullRequest(9, state, false, head, "Fix allocation profile",
                        Optional.empty())));
    }

    @Test
    void anIdleSessionWithAnOpenBranchPrOffersBabysitAfterItsManagement() {
        TaskRow open = withBranchPr(task(false, new TaskPlacement.Idle(true)),
                GhCliService.PrInfo.PrLifecycle.OPEN, "fix-allocation-profile");
        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.RESUME),
                List.of(TaskMenu.Item.BABYSIT_PR, TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                sectionsOf(open));
        assertEquals("Babysit PR #9", BabysitActions.startText(open));
    }

    @Test
    void babysitIsOfferedOnlyForALocalUnpairedSessionWithAnOpenPrOnAPlainBranch() {
        TaskRow base = task(false, new TaskPlacement.Idle(true));
        assertTrue(BabysitActions.offersStart(withBranchPr(base, GhCliService.PrInfo.PrLifecycle.OPEN, "feature/x")));
        assertFalse(BabysitActions.offersStart(base), "no PR the badge join resolved");
        for (GhCliService.PrInfo.PrLifecycle state : List.of(GhCliService.PrInfo.PrLifecycle.MERGED,
                GhCliService.PrInfo.PrLifecycle.CLOSED, GhCliService.PrInfo.PrLifecycle.UNKNOWN)) {
            assertFalse(BabysitActions.offersStart(withBranchPr(base, state, "feature/x")), state.name());
        }
        assertFalse(BabysitActions.offersStart(withBranchPr(base, GhCliService.PrInfo.PrLifecycle.OPEN, "")),
                "a PR with no head branch has nothing to check out");
        assertFalse(BabysitActions.offersStart(withBranchPr(base, GhCliService.PrInfo.PrLifecycle.OPEN, "-x")),
                "an option-like head branch is refused before it reaches git");
        TaskRow targeted = withBranchPr(rowWithTarget(base, "https://github.com/DataDog/profiling-backend/pull/9"),
                GhCliService.PrInfo.PrLifecycle.OPEN, "feature/x");
        assertFalse(BabysitActions.offersStart(targeted),
                "a targeted row's badge is its target's PR, not a branch PR the live join could confirm");
        assertTrue(BabysitActions.offersAssignedStart(targeted), "the target is that row's start");
        TaskRow watched = withBranchPr(base, GhCliService.PrInfo.PrLifecycle.OPEN, "feature/x");
        ManagedSessionId babysitter = ManagedSessionId.newId();
        SessionBabysit part = SessionBabysit.join(List.of(new BabysitPairing(babysitter, watched.session().id(),
                watched.session().repositoryId(), 9, BabysitState.WATCHING)), List.of()).get(watched.session().id());
        assertFalse(BabysitActions.offersStart(withBabysit(watched, part)), "one babysitter per watched session");
    }

    @Test
    void theWatchedSideOffersTheJumpAndAnActiveBabysitterIsNestedNotJumping() {
        TaskRow watched = task(false, new TaskPlacement.Idle(true));
        TaskRow babysitter = task(true, new TaskPlacement.Here());
        Map<ManagedSessionId, SessionBabysit> parts = SessionBabysit.join(List.of(new BabysitPairing(
                babysitter.session().id(), watched.session().id(), watched.session().repositoryId(), 9,
                BabysitState.ESCALATED)), List.of());

        assertEquals(List.of(
                List.of(TaskMenu.Item.SWITCH_TO_TASK, TaskMenu.Item.SWITCH_TO_TASK_IN_OWN_WINDOW),
                List.of(TaskMenu.Item.RESUME),
                List.of(TaskMenu.Item.STOP_BABYSITTING, TaskMenu.Item.ASSOCIATE_PR),
                List.of(TaskMenu.Item.RENAME, TaskMenu.Item.FLAG),
                List.of(TaskMenu.Item.SHOW_BABYSITTER),
                List.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.OPEN_MAIN_CHECKOUT),
                List.of(TaskMenu.Item.DONE_WITH_TASK)),
                sectionsOf(withBabysit(watched, parts.get(watched.session().id()))));
        // An active engagement's babysitter is nested beneath its watched
        // session: no Go to Watched Session, the parent is right there.
        List<List<TaskMenu.Item>> babysitterMenu = sectionsOf(withBabysit(babysitter,
                parts.get(babysitter.session().id())));
        assertTrue(babysitterMenu.stream().noneMatch(section -> section.contains(TaskMenu.Item.SHOW_WATCHED)));
        assertTrue(babysitterMenu.contains(List.of(TaskMenu.Item.STOP_BABYSITTING, TaskMenu.Item.ASSOCIATE_PR)));

        // A stopped engagement: the babysitter keeps its way back, nothing stops twice.
        SessionBabysit stopped = SessionBabysit.join(List.of(new BabysitPairing(babysitter.session().id(),
                watched.session().id(), watched.session().repositoryId(), 9, BabysitState.STOPPED)), List.of())
                .get(babysitter.session().id());
        List<List<TaskMenu.Item>> afterStop = sectionsOf(withBabysit(babysitter, stopped));
        assertTrue(afterStop.contains(List.of(TaskMenu.Item.SHOW_WATCHED)), "the way back, in the related section");
        assertTrue(afterStop.stream().noneMatch(section -> section.contains(TaskMenu.Item.STOP_BABYSITTING)
                || section.contains(TaskMenu.Item.BABYSIT_PR)
                || section.contains(TaskMenu.Item.BABYSIT_ASSIGNED_PR)));
    }

    @Test
    void aTargetedSessionOffersTheAssignedStartInsteadOfTheBranchStart() {
        TaskRow base = task(false, new TaskPlacement.Idle(true));
        TaskRow assignedOnly = rowWithTarget(base, "https://github.com/DataDog/profiling-backend/pull/9");
        assertTrue(BabysitActions.offersAssignedStart(assignedOnly), "an assigned PR is a babysittable PR");
        assertTrue(sectionsOf(assignedOnly).stream().anyMatch(
                section -> section.equals(List.of(TaskMenu.Item.REVIEW_PULL_REQUEST, TaskMenu.Item.BABYSIT_ASSIGNED_PR,
                        TaskMenu.Item.ASSOCIATE_PR))));
        assertTrue(sectionsOf(assignedOnly).stream().noneMatch(section -> section.contains(TaskMenu.Item.BABYSIT_PR)));
        assertEquals("Babysit Assigned PR #9", BabysitActions.assignedStartText(assignedOnly));

        // The row's badge -- the target's own PR, or any other -- never adds
        // the branch start back: the assigned entry alone, on the target.
        for (TaskRow badged : List.of(
                rowWithBranchPr(assignedOnly, 9, "https://github.com/DataDog/profiling-backend/pull/9"),
                rowWithBranchPr(assignedOnly, 12, "https://github.com/DataDog/profiling-backend/pull/12"))) {
            assertTrue(sectionsOf(badged).stream().anyMatch(
                    section -> section.equals(List.of(TaskMenu.Item.REVIEW_PULL_REQUEST, TaskMenu.Item.BABYSIT_ASSIGNED_PR,
                        TaskMenu.Item.ASSOCIATE_PR))));
            assertTrue(sectionsOf(badged).stream().noneMatch(section -> section.contains(TaskMenu.Item.BABYSIT_PR)));
            assertEquals("Babysit Assigned PR #9", BabysitActions.assignedStartText(badged));
        }
    }

    @Test
    void reviewPrNamesTheAssignedPrElseTheBranchesOpenGitHubPr() {
        TaskRow base = task(false, new TaskPlacement.Idle(true));
        assertTrue(TaskActions.reviewablePullRequest(base).isEmpty(), "no PR, nothing to review");
        assertTrue(sectionsOf(base).stream().noneMatch(section -> section.contains(TaskMenu.Item.REVIEW_PULL_REQUEST)));

        TaskRow branchOnly = rowWithBranchPr(base, 12, "https://github.com/DataDog/profiling-backend/pull/12");
        assertEquals(Optional.of(new PullRequestTarget("github.com/DataDog/profiling-backend", 12)),
                TaskActions.reviewablePullRequest(branchOnly));
        assertTrue(sectionsOf(branchOnly).stream().anyMatch(section -> section.contains(TaskMenu.Item.REVIEW_PULL_REQUEST)));

        TaskRow assigned = rowWithBranchPr(rowWithTarget(base, "https://github.com/DataDog/profiling-backend/pull/9"),
                12, "https://github.com/DataDog/profiling-backend/pull/12");
        assertEquals(9, TaskActions.reviewablePullRequest(assigned).orElseThrow().number(),
                "the assigned PR is what the session names, whatever its branch shows");

        TaskRow enterprise = rowWithBranchPr(base, 4, "https://ghe.example.com/team/app/pull/4");
        assertTrue(TaskActions.reviewablePullRequest(enterprise).isEmpty(),
                "the URL review accepts github.com PRs only");
    }

    @Test
    void anEngagedOrRemoteTargetedSessionIsNotAssignedStartable() {
        TaskRow base = rowWithTarget(task(false, new TaskPlacement.Idle(true)),
                "https://github.com/DataDog/profiling-backend/pull/9");
        ManagedSessionId babysitter = ManagedSessionId.newId();
        SessionBabysit part = SessionBabysit.join(List.of(new BabysitPairing(babysitter, base.session().id(),
                base.session().repositoryId(), 9, BabysitState.WATCHING)), List.of()).get(base.session().id());
        assertFalse(BabysitActions.offersAssignedStart(withBabysit(base, part)),
                "one babysitter per watched session, whatever the PR's source");

        TaskRow remote = new TaskRow(base.session().toBuilder().workspaceBox(Optional.of(new WorkspaceBoxBinding(
                        "drydock-profiling-backend", "/home/user/profiling-backend"))).build(),
                base.activity(), base.running(), base.branch(), base.placement(), base.readOnly(),
                base.folderMissing(), base.resumable());
        assertTrue(remote.session().workspaceBox().isPresent());
        assertTrue(remote.session().targetPullRequest().isPresent());
        assertFalse(BabysitActions.offersAssignedStart(remote), "a babysitter checks out on this Mac, not the box");
    }

    @Test
    void prSubgroupMenuEntriesFollowPullRequestsEnabledAndRowKind() {
        TaskMenu.MenuFacts prsEnabled = new TaskMenu.MenuFacts(false, false, true, false, false,
                List.of(), List.of(), List.of(), null, null, null);
        TaskNode.ProjectRow project = new TaskNode.ProjectRow(
                SharedProject.local(RepositoryId.newId(), ROOT, "profiling-backend", NOW),
                false, true, List.of(), List.of(), 0);
        TaskNode.Section prSection = new TaskNode.Section(TaskNode.SectionKind.PULL_REQUESTS,
                List.of(new TaskNode.Placeholder(TaskTreeModel.NOT_LOADED)));
        TaskNode.PrGroupRow prGroup = new TaskNode.PrGroupRow(ROOT, new PrGroup("pg-1", "Profiling", "comp: profiling"),
                List.of(new TaskNode.Placeholder(TaskTreeModel.NOT_LOADED)));
        TaskNode.AllPullRequestsRow allPrs = new TaskNode.AllPullRequestsRow(ROOT,
                List.of(new TaskNode.Placeholder(TaskTreeModel.NOT_LOADED)));

        assertEquals(List.of(
                List.of(TaskMenu.Item.ADD_PR_GROUP, TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.REFRESH)),
                TaskMenu.sections(prSection, List.of(prSection), prsEnabled));
        assertEquals(List.of(
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.REFRESH)),
                TaskMenu.sections(prSection, List.of(prSection), NO_TRANSFER));
        assertTrue(TaskMenu.sections(project, List.of(project), prsEnabled).stream()
                .anyMatch(section -> section.contains(TaskMenu.Item.ADD_PR_GROUP)));
        assertTrue(TaskMenu.sections(project, List.of(project), NO_TRANSFER).stream()
                .noneMatch(section -> section.contains(TaskMenu.Item.ADD_PR_GROUP)));

        assertEquals(List.of(
                List.of(TaskMenu.Item.EDIT_PR_GROUP),
                List.of(TaskMenu.Item.REFRESH),
                List.of(TaskMenu.Item.DELETE_PR_GROUP)),
                TaskMenu.sections(prGroup, List.of(prGroup), NO_TRANSFER));
        assertEquals(List.of(
                List.of(TaskMenu.Item.REPOSITORY_SETTINGS),
                List.of(TaskMenu.Item.REFRESH)),
                TaskMenu.sections(allPrs, List.of(allPrs), NO_TRANSFER));
    }
}
