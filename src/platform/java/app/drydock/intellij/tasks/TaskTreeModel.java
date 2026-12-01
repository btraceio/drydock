package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionActivity;
import app.drydock.git.BranchCatalog;
import app.drydock.git.BranchRef;
import app.drydock.git.GhCliService.IssueListing;
import app.drydock.git.GhCliService.OpenIssue;
import app.drydock.git.GhCliService.BranchPullRequest;
import app.drydock.git.GhCliService.OpenPullRequest;
import app.drydock.git.GhCliService.PullRequestListing;
import app.drydock.git.JiraIssue;
import app.drydock.git.JiraIssueListing;
import app.drydock.git.WorktreeService.Worktree;
import app.drydock.intellij.agent.SessionCommands;
import app.drydock.intellij.tasks.TaskNode.BranchRow;
import app.drydock.intellij.tasks.TaskNode.AddCurrentProject;
import app.drydock.intellij.tasks.TaskNode.AllPullRequestsRow;
import app.drydock.intellij.tasks.TaskNode.Deferred;
import app.drydock.intellij.tasks.TaskNode.Ghost;
import app.drydock.intellij.tasks.TaskNode.GhostSource;
import app.drydock.intellij.tasks.TaskNode.GitHubNode;
import app.drydock.intellij.tasks.TaskNode.IdleWorktree;
import app.drydock.intellij.tasks.TaskNode.IssueRow;
import app.drydock.intellij.tasks.TaskNode.JiraGroupRow;
import app.drydock.intellij.tasks.TaskNode.JiraIssueRow;
import app.drydock.intellij.tasks.TaskNode.JiraNode;
import app.drydock.intellij.tasks.TaskNode.ListProblem;
import app.drydock.intellij.tasks.TaskNode.Placeholder;
import app.drydock.intellij.tasks.TaskNode.PrGroupRow;
import app.drydock.intellij.tasks.TaskNode.ProjectRow;
import app.drydock.review.RepositoryPullRequests;
import app.drydock.intellij.tasks.TaskNode.PullRequestRow;
import app.drydock.intellij.tasks.TaskNode.Section;
import app.drydock.intellij.tasks.TaskNode.SectionKind;
import app.drydock.intellij.tasks.TaskNode.StaleWorktrees;
import app.drydock.intellij.tasks.TaskNode.TaskRow;
import app.drydock.intellij.tasks.TaskNode.WorktreeGroup;
import app.drydock.projects.SharedProject;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The shape of the Drydock tool window's tree, decided in one pure place:
 * registered projects, and under each separate Sessions and sessionless
 * Worktrees sections. Sessions split into Active and Inactive when both are
 * present, and remain grouped by worktree within their activity band.
 *
 * <p>A task (an agent session) is placed by where it works, not by the
 * repository id it was recorded under: its working directory resolves to a
 * main checkout ({@code mainRootOf}, from {@code git worktree list}), and
 * that main checkout's registered project is its parent. When git can no
 * longer resolve it — a worktree removed outside Drydock — the longest
 * registered root containing it takes it, else the main checkout the task
 * recorded when it was started, so a task never just vanishes.
 * Sessions are placed this way because the plugin's catalog records each
 * worktree as its own repository, and because a project removed and added
 * again must get its old tasks back.</p>
 *
 * <p>Every path in {@link Inputs} is expected to be canonical already;
 * this class does no I/O.</p>
 *
 * <p>A session whose engagement is active as the babysitter is never a row
 * of its own: it nests beneath the watched session's row, wherever that
 * row sits (a worktree group, the Inactive band, the unregistered current
 * project's rows). A babysitter whose watched row is built nowhere — the
 * watched session is unplaced or under an unregistered project — is
 * hidden: an engagement is shown through its watched session or not at
 * all. A stopped pairing's babysitter, when its row still exists (expiry
 * has not removed it yet), places like any ordinary session.</p>
 */
public final class TaskTreeModel {

    static final Duration STALE_AFTER = Duration.ofDays(7);

    /** The muted child of a configured listing node the user has not opened yet. */
    static final String NOT_LOADED = "Not loaded";

    /** The child of an opened listing node whose first answer is still running. */
    static final String LOADING_ISSUES = "Loading issues…";

    /** The one child of a listing that answered with nothing: the renderer's "answered" discriminator. */
    static final String NO_ISSUES = "No issues";

    /** The child of an opened PR folder whose first answer is still running. */
    static final String LOADING_PULL_REQUESTS = "Loading pull requests…";

    /** The one child of a PR folder listing that answered with nothing: the renderer's "answered" discriminator. */
    static final String NO_PULL_REQUESTS = "No pull requests";

    private TaskTreeModel() {
    }

    /**
     * Everything the tree is built from.
     *
     * @param mainRootOf      canonical working directory or worktree → its canonical main checkout
     * @param currentMainRoot this window's project's main checkout, if it has one
     * @param currentWorkingRoot this window's project directory (a worktree or the main checkout)
     * @param missingFolders  registered roots whose folder does not exist
     * @param recordedRoots   the canonical root of the repository each session was recorded under (the
     *                        plugin's own catalog): a task started from New task records its main checkout
     */
    /** The window showing a running agent: its canonical project directory, and its repo's name. */
    public record Host(Path base, String repo) {
        public Host {
            Objects.requireNonNull(base, "base");
            Objects.requireNonNull(repo, "repo");
        }
    }

    public record Inputs(List<SharedProject> projects, List<ManagedAgentSession> sessions,
                         Map<Path, List<Worktree>> worktreesByMainRoot, Map<Path, Path> mainRootOf,
                         Optional<Path> currentMainRoot, Optional<Path> currentWorkingRoot,
                         Map<ManagedSessionId, Optional<SessionActivity>> activity, Set<ManagedSessionId> running,
                         Map<ManagedSessionId, Host> hosts, Set<Path> missingFolders,
                         Map<RepositoryId, Path> recordedRoots,
                         Set<Path> worktreeContainers, Set<Path> pullRequestContainers,
                         Set<Path> githubIssueRoots, Set<Path> githubGhostRoots,
                         Set<Path> jiraRoots, Set<Path> jiraGhostRoots,
                         Set<Path> openFolders, Map<Path, Instant> lastActivity, Instant now,
                         Map<Path, IssueListing> issuesByMainRoot,
                         Map<Path, List<JiraGroups.Listing>> jiraGroupsByMainRoot,
                         Map<Path, PullRequestListing> pullRequestsByMainRoot,
                         Map<Path, List<Worktree>> pullRequestDedupWorktrees,
                         Optional<String> listProblem, String filter,
                         List<String> prTerms, List<String> issueTerms, Optional<Path> focusRoot,
                         Map<ManagedSessionId, Boolean> resumable,
                         Map<ManagedSessionId, BranchPullRequest> pullRequestsBySession,
                         Map<ManagedSessionId, SearchRefs.ItemRefs> sessionRefs,
                         Map<Path, List<SearchRefs.LooseTaskRefs>> looseTaskRefsByMainRoot,
                         Set<Path> pendingIssueRoots,
                         Set<ListingExpansionTracker.GroupKey> pendingJiraGroups,
                         Map<ManagedSessionId, SessionBabysit> babysitBySession,
                         Map<Path, BranchCatalog> branchesByMainRoot,
                         Map<Path, List<PrGroups.Listing>> prGroupsByMainRoot,
                         Set<Path> pendingAllPullRequests,
                         Set<ListingExpansionTracker.GroupKey> pendingPrGroups,
                         Set<Path> worktreeSectionRoots) {
        public Inputs {
            projects = List.copyOf(projects);
            sessions = List.copyOf(sessions);
            worktreesByMainRoot = Map.copyOf(worktreesByMainRoot);
            mainRootOf = Map.copyOf(mainRootOf);
            hosts = Map.copyOf(hosts);
            Objects.requireNonNull(currentMainRoot, "currentMainRoot");
            Objects.requireNonNull(currentWorkingRoot, "currentWorkingRoot");
            activity = Map.copyOf(activity);
            running = Set.copyOf(running);
            missingFolders = Set.copyOf(missingFolders);
            recordedRoots = Map.copyOf(recordedRoots);
            worktreeContainers = Set.copyOf(worktreeContainers);
            pullRequestContainers = Set.copyOf(pullRequestContainers);
            githubIssueRoots = Set.copyOf(githubIssueRoots);
            githubGhostRoots = Set.copyOf(githubGhostRoots);
            jiraRoots = Set.copyOf(jiraRoots);
            jiraGhostRoots = Set.copyOf(jiraGhostRoots);
            openFolders = Set.copyOf(openFolders);
            lastActivity = Map.copyOf(lastActivity);
            Objects.requireNonNull(now, "now");
            issuesByMainRoot = Map.copyOf(issuesByMainRoot);
            jiraGroupsByMainRoot = Map.copyOf(jiraGroupsByMainRoot);
            jiraGroupsByMainRoot.values().forEach(children -> children.forEach(Objects::requireNonNull));
            pullRequestsByMainRoot = Map.copyOf(pullRequestsByMainRoot);
            pullRequestDedupWorktrees = Map.copyOf(pullRequestDedupWorktrees);
            Objects.requireNonNull(listProblem, "listProblem");
            filter = filter == null ? "" : filter.strip();
            prTerms = List.copyOf(prTerms);
            issueTerms = List.copyOf(issueTerms);
            Objects.requireNonNull(focusRoot, "focusRoot");
            resumable = Map.copyOf(resumable);
            pullRequestsBySession = Map.copyOf(pullRequestsBySession);
            sessionRefs = Map.copyOf(sessionRefs);
            Map<Path, List<SearchRefs.LooseTaskRefs>> copiedLooseRefs = new LinkedHashMap<>();
            looseTaskRefsByMainRoot.forEach((root, refs) -> copiedLooseRefs.put(root, List.copyOf(refs)));
            looseTaskRefsByMainRoot = Map.copyOf(copiedLooseRefs);
            pendingIssueRoots = Set.copyOf(pendingIssueRoots);
            pendingJiraGroups = Set.copyOf(pendingJiraGroups);
            babysitBySession = Map.copyOf(babysitBySession);
            branchesByMainRoot = Map.copyOf(branchesByMainRoot);
            prGroupsByMainRoot = Map.copyOf(prGroupsByMainRoot);
            prGroupsByMainRoot.values().forEach(children -> children.forEach(Objects::requireNonNull));
            pendingAllPullRequests = Set.copyOf(pendingAllPullRequests);
            pendingPrGroups = Set.copyOf(pendingPrGroups);
            worktreeSectionRoots = Set.copyOf(worktreeSectionRoots);
        }

        /**
         * The shape before the Worktrees section loaded on its own trigger:
         * every root with a worktree listing shows its Worktrees section.
         * The current shape separates the two, because the listing also
         * serves the session rows' branch labels and the Branches section's
         * occupancy while only {@code worktreeSectionRoots} — the roots whose
         * Worktrees section was opened, with its activity stamps gathered —
         * show the section's rows.
         */
        public Inputs(List<SharedProject> projects, List<ManagedAgentSession> sessions,
                      Map<Path, List<Worktree>> worktreesByMainRoot, Map<Path, Path> mainRootOf,
                      Optional<Path> currentMainRoot, Optional<Path> currentWorkingRoot,
                      Map<ManagedSessionId, Optional<SessionActivity>> activity, Set<ManagedSessionId> running,
                      Map<ManagedSessionId, Host> hosts, Set<Path> missingFolders,
                      Map<RepositoryId, Path> recordedRoots,
                      Set<Path> worktreeContainers, Set<Path> pullRequestContainers,
                      Set<Path> githubIssueRoots, Set<Path> githubGhostRoots,
                      Set<Path> jiraRoots, Set<Path> jiraGhostRoots,
                      Set<Path> openFolders, Map<Path, Instant> lastActivity, Instant now,
                      Map<Path, IssueListing> issuesByMainRoot,
                      Map<Path, List<JiraGroups.Listing>> jiraGroupsByMainRoot,
                      Map<Path, PullRequestListing> pullRequestsByMainRoot,
                      Map<Path, List<Worktree>> pullRequestDedupWorktrees,
                      Optional<String> listProblem, String filter,
                      List<String> prTerms, List<String> issueTerms, Optional<Path> focusRoot,
                      Map<ManagedSessionId, Boolean> resumable,
                      Map<ManagedSessionId, BranchPullRequest> pullRequestsBySession,
                      Map<ManagedSessionId, SearchRefs.ItemRefs> sessionRefs,
                      Map<Path, List<SearchRefs.LooseTaskRefs>> looseTaskRefsByMainRoot,
                      Set<Path> pendingIssueRoots,
                      Set<ListingExpansionTracker.GroupKey> pendingJiraGroups,
                      Map<ManagedSessionId, SessionBabysit> babysitBySession,
                      Map<Path, BranchCatalog> branchesByMainRoot,
                      Map<Path, List<PrGroups.Listing>> prGroupsByMainRoot,
                      Set<Path> pendingAllPullRequests,
                      Set<ListingExpansionTracker.GroupKey> pendingPrGroups) {
            this(projects, sessions, worktreesByMainRoot, mainRootOf, currentMainRoot, currentWorkingRoot,
                    activity, running, hosts, missingFolders, recordedRoots, worktreeContainers,
                    pullRequestContainers, githubIssueRoots, githubGhostRoots, jiraRoots, jiraGhostRoots,
                    openFolders, lastActivity, now, issuesByMainRoot, jiraGroupsByMainRoot,
                    pullRequestsByMainRoot, pullRequestDedupWorktrees, listProblem, filter, prTerms, issueTerms,
                    focusRoot, resumable, pullRequestsBySession, sessionRefs, looseTaskRefsByMainRoot,
                    pendingIssueRoots, pendingJiraGroups, babysitBySession, branchesByMainRoot,
                    prGroupsByMainRoot, pendingAllPullRequests, pendingPrGroups, worktreesByMainRoot.keySet());
        }

        /** The shape before PR subgroups existed: none defined, none pending. */
        public Inputs(List<SharedProject> projects, List<ManagedAgentSession> sessions,
                      Map<Path, List<Worktree>> worktreesByMainRoot, Map<Path, Path> mainRootOf,
                      Optional<Path> currentMainRoot, Optional<Path> currentWorkingRoot,
                      Map<ManagedSessionId, Optional<SessionActivity>> activity, Set<ManagedSessionId> running,
                      Map<ManagedSessionId, Host> hosts, Set<Path> missingFolders,
                      Map<RepositoryId, Path> recordedRoots,
                      Set<Path> worktreeContainers, Set<Path> pullRequestContainers,
                      Set<Path> githubIssueRoots, Set<Path> githubGhostRoots,
                      Set<Path> jiraRoots, Set<Path> jiraGhostRoots,
                      Set<Path> openFolders, Map<Path, Instant> lastActivity, Instant now,
                      Map<Path, IssueListing> issuesByMainRoot,
                      Map<Path, List<JiraGroups.Listing>> jiraGroupsByMainRoot,
                      Map<Path, PullRequestListing> pullRequestsByMainRoot,
                      Map<Path, List<Worktree>> pullRequestDedupWorktrees,
                      Optional<String> listProblem, String filter,
                      List<String> prTerms, List<String> issueTerms, Optional<Path> focusRoot,
                      Map<ManagedSessionId, Boolean> resumable,
                      Map<ManagedSessionId, BranchPullRequest> pullRequestsBySession,
                      Map<ManagedSessionId, SearchRefs.ItemRefs> sessionRefs,
                      Map<Path, List<SearchRefs.LooseTaskRefs>> looseTaskRefsByMainRoot,
                      Set<Path> pendingIssueRoots,
                      Set<ListingExpansionTracker.GroupKey> pendingJiraGroups,
                      Map<ManagedSessionId, SessionBabysit> babysitBySession,
                      Map<Path, BranchCatalog> branchesByMainRoot) {
            this(projects, sessions, worktreesByMainRoot, mainRootOf, currentMainRoot, currentWorkingRoot,
                    activity, running, hosts, missingFolders, recordedRoots, worktreeContainers,
                    pullRequestContainers, githubIssueRoots, githubGhostRoots, jiraRoots, jiraGhostRoots,
                    openFolders, lastActivity, now, issuesByMainRoot, jiraGroupsByMainRoot,
                    pullRequestsByMainRoot, pullRequestDedupWorktrees, listProblem, filter, prTerms, issueTerms,
                    focusRoot, resumable, pullRequestsBySession, sessionRefs, looseTaskRefsByMainRoot,
                    pendingIssueRoots, pendingJiraGroups, babysitBySession, branchesByMainRoot,
                    Map.of(), Set.of(), Set.of());
        }

        /** The shape before sessions carried their babysitting engagement: none known. */
        public Inputs(List<SharedProject> projects, List<ManagedAgentSession> sessions,
                      Map<Path, List<Worktree>> worktreesByMainRoot, Map<Path, Path> mainRootOf,
                      Optional<Path> currentMainRoot, Optional<Path> currentWorkingRoot,
                      Map<ManagedSessionId, Optional<SessionActivity>> activity, Set<ManagedSessionId> running,
                      Map<ManagedSessionId, Host> hosts, Set<Path> missingFolders,
                      Map<RepositoryId, Path> recordedRoots,
                      Set<Path> worktreeContainers, Set<Path> pullRequestContainers,
                      Set<Path> githubIssueRoots, Set<Path> githubGhostRoots,
                      Set<Path> jiraRoots, Set<Path> jiraGhostRoots,
                      Set<Path> openFolders, Map<Path, Instant> lastActivity, Instant now,
                      Map<Path, IssueListing> issuesByMainRoot,
                      Map<Path, List<JiraGroups.Listing>> jiraGroupsByMainRoot,
                      Map<Path, PullRequestListing> pullRequestsByMainRoot,
                      Map<Path, List<Worktree>> pullRequestDedupWorktrees,
                      Optional<String> listProblem, String filter,
                      List<String> prTerms, List<String> issueTerms, Optional<Path> focusRoot,
                      Map<ManagedSessionId, Boolean> resumable,
                      Map<ManagedSessionId, BranchPullRequest> pullRequestsBySession,
                      Map<ManagedSessionId, SearchRefs.ItemRefs> sessionRefs,
                      Map<Path, List<SearchRefs.LooseTaskRefs>> looseTaskRefsByMainRoot,
                      Set<Path> pendingIssueRoots,
                      Set<ListingExpansionTracker.GroupKey> pendingJiraGroups) {
            this(projects, sessions, worktreesByMainRoot, mainRootOf, currentMainRoot, currentWorkingRoot,
                    activity, running, hosts, missingFolders, recordedRoots, worktreeContainers,
                    pullRequestContainers, githubIssueRoots, githubGhostRoots, jiraRoots, jiraGhostRoots,
                    openFolders, lastActivity, now, issuesByMainRoot, jiraGroupsByMainRoot,
                    pullRequestsByMainRoot, pullRequestDedupWorktrees, listProblem, filter, prTerms, issueTerms,
                    focusRoot, resumable, pullRequestsBySession, sessionRefs, looseTaskRefsByMainRoot,
                    pendingIssueRoots, pendingJiraGroups, Map.of(), Map.of());
        }

        /** Compatibility with the previous full constructor, before item search references were carried. */
        public Inputs(List<SharedProject> projects, List<ManagedAgentSession> sessions,
                      Map<Path, List<Worktree>> worktreesByMainRoot, Map<Path, Path> mainRootOf,
                      Optional<Path> currentMainRoot, Optional<Path> currentWorkingRoot,
                      Map<ManagedSessionId, Optional<SessionActivity>> activity, Set<ManagedSessionId> running,
                      Map<ManagedSessionId, Host> hosts, Set<Path> missingFolders,
                      Map<RepositoryId, Path> recordedRoots,
                      Set<Path> worktreeContainers, Set<Path> pullRequestContainers,
                      Set<Path> githubIssueRoots, Set<Path> githubGhostRoots,
                      Set<Path> jiraRoots, Set<Path> jiraGhostRoots,
                      Set<Path> openFolders, Map<Path, Instant> lastActivity, Instant now,
                      Map<Path, IssueListing> issuesByMainRoot,
                      Map<Path, List<JiraGroups.Listing>> jiraGroupsByMainRoot,
                      Map<Path, PullRequestListing> pullRequestsByMainRoot,
                      Map<Path, List<Worktree>> pullRequestDedupWorktrees,
                      Optional<String> listProblem, String filter, List<String> prTerms, List<String> issueTerms,
                      Optional<Path> focusRoot, Map<ManagedSessionId, Boolean> resumable,
                      Map<ManagedSessionId, BranchPullRequest> pullRequestsBySession) {
            this(projects, sessions, worktreesByMainRoot, mainRootOf, currentMainRoot, currentWorkingRoot,
                    activity, running, hosts, missingFolders, recordedRoots, worktreeContainers,
                    pullRequestContainers, githubIssueRoots, githubGhostRoots, jiraRoots, jiraGhostRoots,
                    openFolders, lastActivity, now, issuesByMainRoot, jiraGroupsByMainRoot,
                    pullRequestsByMainRoot, pullRequestDedupWorktrees, listProblem, filter, prTerms, issueTerms,
                    focusRoot, resumable, pullRequestsBySession, Map.of(), Map.of(), Set.of(), Set.of());
        }

        /** These inputs with the Projects tree's scope: the plain search text, the {@code pr:}/{@code issue:}
         *  terms, and the focused project ({@code project:} chip). Everything else unchanged. Pure. */
        public Inputs withScope(String filter, List<String> prTerms, List<String> issueTerms,
                                Optional<Path> focusRoot) {
            return new Inputs(projects, sessions, worktreesByMainRoot, mainRootOf, currentMainRoot,
                    currentWorkingRoot, activity, running, hosts, missingFolders, recordedRoots, worktreeContainers,
                    pullRequestContainers, githubIssueRoots, githubGhostRoots, jiraRoots, jiraGhostRoots, openFolders,
                    lastActivity, now, issuesByMainRoot, jiraGroupsByMainRoot, pullRequestsByMainRoot,
                    pullRequestDedupWorktrees, listProblem, filter, prTerms, issueTerms, focusRoot,
                    resumable, pullRequestsBySession, sessionRefs, looseTaskRefsByMainRoot,
                    pendingIssueRoots, pendingJiraGroups, babysitBySession, branchesByMainRoot,
                    prGroupsByMainRoot, pendingAllPullRequests, pendingPrGroups, worktreeSectionRoots);
        }

        /** These inputs with item references available to the scoped search matcher. Pure. */
        public Inputs withMatchRefs(Map<ManagedSessionId, SearchRefs.ItemRefs> sessions,
                                    Map<Path, List<SearchRefs.LooseTaskRefs>> looseTasks) {
            return new Inputs(projects, this.sessions, worktreesByMainRoot, mainRootOf, currentMainRoot,
                    currentWorkingRoot, activity, running, hosts, missingFolders, recordedRoots, worktreeContainers,
                    pullRequestContainers, githubIssueRoots, githubGhostRoots, jiraRoots, jiraGhostRoots, openFolders,
                    lastActivity, now, issuesByMainRoot, jiraGroupsByMainRoot, pullRequestsByMainRoot,
                    pullRequestDedupWorktrees, listProblem, filter, prTerms, issueTerms, focusRoot,
                    resumable, pullRequestsBySession, sessions, looseTasks,
                    pendingIssueRoots, pendingJiraGroups, babysitBySession, branchesByMainRoot,
                    prGroupsByMainRoot, pendingAllPullRequests, pendingPrGroups, worktreeSectionRoots);
        }

        /** The shape before sessions carried their branch's pull request: none known, no listing pending. */
        public Inputs(List<SharedProject> projects, List<ManagedAgentSession> sessions,
                      Map<Path, List<Worktree>> worktreesByMainRoot, Map<Path, Path> mainRootOf,
                      Optional<Path> currentMainRoot, Optional<Path> currentWorkingRoot,
                      Map<ManagedSessionId, Optional<SessionActivity>> activity, Set<ManagedSessionId> running,
                      Map<ManagedSessionId, Host> hosts, Set<Path> missingFolders,
                      Map<RepositoryId, Path> recordedRoots,
                      Set<Path> worktreeContainers, Set<Path> pullRequestContainers,
                      Set<Path> githubIssueRoots, Set<Path> githubGhostRoots,
                      Set<Path> jiraRoots, Set<Path> jiraGhostRoots,
                      Set<Path> openFolders, Map<Path, Instant> lastActivity, Instant now,
                      Map<Path, IssueListing> issuesByMainRoot,
                      Map<Path, List<JiraGroups.Listing>> jiraGroupsByMainRoot,
                      Map<Path, PullRequestListing> pullRequestsByMainRoot,
                      Map<Path, List<Worktree>> pullRequestDedupWorktrees,
                      Optional<String> listProblem, String filter,
                      Map<ManagedSessionId, Boolean> resumable,
                      Map<ManagedSessionId, BranchPullRequest> pullRequestsBySession) {
            this(projects, sessions, worktreesByMainRoot, mainRootOf, currentMainRoot, currentWorkingRoot,
                    activity, running, hosts, missingFolders, recordedRoots, worktreeContainers,
                    pullRequestContainers, githubIssueRoots, githubGhostRoots, jiraRoots, jiraGhostRoots,
                    openFolders, lastActivity, now, issuesByMainRoot, jiraGroupsByMainRoot,
                    pullRequestsByMainRoot, pullRequestDedupWorktrees, listProblem, filter,
                    List.of(), List.of(), Optional.empty(),
                    resumable, pullRequestsBySession, Map.of(), Map.of(), Set.of(), Set.of());
        }
    }

    public static List<TaskNode> build(Inputs in) {
        // A remote (SSH) project shows like a local one minus everything
        // that reads this machine's disk: the gather gave it no worktrees,
        // no issue or PR containers and no folder-missing check, so the
        // children() pass below adds it a Sessions section and nothing else
        // (spec: SSH remote repositories — still working: sessions per the
        // degraded contract).
        List<SharedProject> local = in.projects().stream().toList();
        // The project: chip scopes the tree to the focused project: every
        // other registered project row (and the unregistered add row) is
        // hidden, mirroring the inbox. A focus whose project is no longer
        // registered shows nothing; the panel clears the saved filter on the
        // next apply.
        if (in.focusRoot().isPresent()) {
            Path focused = in.focusRoot().get();
            local = local.stream().filter(project -> project.root().equals(focused)).toList();
        }
        Map<Path, List<TaskRow>> tasksByMain = new LinkedHashMap<>();
        Map<ManagedSessionId, List<TaskRow>> babysittersByWatched = new LinkedHashMap<>();
        Map<Path, List<TaskRow>> babysittersByMain = new LinkedHashMap<>();
        for (ManagedAgentSession session : in.sessions()) {
            if (session.agentKind() == AgentKind.TERMINAL) {
                continue;
            }
            SessionBabysit part = in.babysitBySession().get(session.id());
            if (part != null && part.role() == SessionBabysit.Role.BABYSITTER && part.active()) {
                placement(in, local, session).ifPresent(main -> {
                    TaskRow babysitter = row(in, main, session);
                    babysittersByWatched.computeIfAbsent(part.pairing().watchedId(), ignored -> new ArrayList<>())
                            .add(babysitter);
                    babysittersByMain.computeIfAbsent(main, ignored -> new ArrayList<>()).add(babysitter);
                });
                continue;
            }
            placement(in, local, session).ifPresent(main ->
                    tasksByMain.computeIfAbsent(main, ignored -> new ArrayList<>()).add(row(in, main, session)));
        }
        List<TaskRow> hiddenBabysitters = nestBabysitters(tasksByMain, babysittersByWatched);
        Set<ManagedSessionId> hiddenBabysitterIds = new LinkedHashSet<>();
        hiddenBabysitters.forEach(babysitter -> hiddenBabysitterIds.add(babysitter.session().id()));

        List<TaskNode> nodes = new ArrayList<>();
        in.listProblem().ifPresent(message -> nodes.add(new TaskNode.ListProblem(message)));
        Optional<Path> current = in.currentMainRoot();
        boolean scoped = in.focusRoot().isPresent();
        if (!scoped && current.isPresent() && local.stream().noneMatch(project -> project.root().equals(current.get()))) {
            Path root = current.get();
            String name = String.valueOf(root.getFileName());
            // The current project keeps showing, with the filter applied to its tasks.
            String itemFilter = itemFilter(in.filter(), nameMatch(in.filter(), name));
            nodes.add(new AddCurrentProject(root, name));
            nodes.addAll(sorted(tasksByMain.getOrDefault(root, List.of())).stream()
                    .filter(task -> matches(itemFilter, task))
                    .toList());
        }

        List<SharedProject> ordered = new ArrayList<>(local);
        ordered.sort(Comparator.comparing((SharedProject project) -> !project.root().equals(current.orElse(null)))
                .thenComparing(project -> project.displayName().toLowerCase(Locale.ROOT)));
        // A pr:/issue: term narrows listing rows and can also retain a
        // project through one visible inbox item whose references satisfy
        // all terms together; the item matcher below keeps those semantics aligned.
        boolean termsConstrain = !in.prTerms().isEmpty() || !in.issueTerms().isEmpty();
        for (SharedProject project : ordered) {
            boolean thisWindow = project.root().equals(current.orElse(null));
            boolean nameMatch = nameMatch(in.filter(), project.displayName());
            String itemFilter = itemFilter(in.filter(), nameMatch);
            List<TaskRow> hiddenForProject = babysittersByMain.getOrDefault(project.root(), List.of()).stream()
                    .filter(babysitter -> hiddenBabysitterIds.contains(babysitter.session().id()))
                    .toList();
            Children classified = children(in, project.root(),
                    tasksByMain.getOrDefault(project.root(), List.of()), hiddenForProject, itemFilter,
                    !in.filter().isEmpty() || termsConstrain);
            if (termsConstrain && !classified.termsMatched() && !nameMatch) {
                continue;
            }
            boolean constrained = !in.filter().isEmpty() || termsConstrain;
            if (classified.visible().isEmpty() && constrained && !thisWindow && !nameMatch
                    && !(termsConstrain && classified.termsMatched())) {
                continue;
            }
            int running = (int) runningCount(tasksByMain.getOrDefault(project.root(), List.of()))
                    + (int) hiddenForProject.stream().filter(TaskRow::running).count();
            nodes.add(new ProjectRow(project, in.missingFolders().contains(project.root()), thisWindow,
                    classified.visible(), classified.inactive(), running));
        }
        return nodes;
    }

    /**
     * The Projects view of built rows: the same rows without their sessions,
     * which the inbox shows. A project row keeps its Worktrees, Issues and
     * Pull Requests sections and loses its Sessions section; the loose
     * session rows of this window's unregistered project go, its "add" row
     * stays. Pure.
     */
    static List<TaskNode> projectsView(List<TaskNode> nodes) {
        List<TaskNode> out = new ArrayList<>(nodes.size());
        for (TaskNode node : nodes) {
            switch (node) {
                case TaskRow ignored -> {
                }
                case WorktreeGroup ignored -> {
                }
                case ProjectRow row -> out.add(new ProjectRow(row.project(), row.folderMissing(), row.isThisWindow(),
                        row.children().stream()
                                .filter(child -> !(child instanceof Section section
                                        && section.kind() == SectionKind.SESSIONS))
                                .toList(),
                        row.inactiveWorktrees(), row.running()));
                default -> out.add(node);
            }
        }
        return out;
    }

    /**
     * Every stale worktree row the shown projects carry, keyed by each
     * project's main root — the shape the removal flow needs, since a
     * worktree is removed under its own project's root. Only the Worktrees
     * section's stale group counts: its entries are unlocked, unopened and
     * past the stale threshold, so every one of them is removable. Pure.
     */
    public static Map<Path, List<IdleWorktree>> staleWorktreesByRoot(List<TaskNode> nodes) {
        Map<Path, List<IdleWorktree>> byRoot = new LinkedHashMap<>();
        for (TaskNode node : nodes) {
            if (node instanceof ProjectRow row) {
                List<IdleWorktree> stale = new ArrayList<>();
                collectStale(row.children(), stale);
                if (!stale.isEmpty()) {
                    byRoot.put(row.project().root(), stale);
                }
            }
        }
        return byRoot;
    }

    private static void collectStale(List<TaskNode> nodes, List<IdleWorktree> out) {
        for (TaskNode node : nodes) {
            if (node instanceof Section section && section.kind() == SectionKind.WORKTREES) {
                section.children().forEach(child -> {
                    if (child instanceof StaleWorktrees stale) {
                        out.addAll(stale.worktrees());
                    }
                });
            }
        }
    }

    /**
     * Removes worktree rows from an already-built model. This is the fast UI
     * acknowledgement after git confirms deletion; a full rebuild still
     * follows to reconcile the model with disk.
     */
    static List<TaskNode> withoutWorktrees(List<TaskNode> nodes, Set<Path> removed) {
        return nodes.stream().map(node -> withoutWorktrees(node, removed)).flatMap(Optional::stream).toList();
    }

    private static Optional<TaskNode> withoutWorktrees(TaskNode node, Set<Path> removed) {
        return switch (node) {
            case ProjectRow row -> Optional.of(new ProjectRow(row.project(), row.folderMissing(), row.isThisWindow(),
                    withoutWorktrees(row.children(), removed), row.inactiveWorktrees().stream()
                            .filter(worktree -> !removed.contains(worktree.worktree())).toList(), row.running()));
            case Section section -> {
                List<TaskNode> children = withoutWorktrees(section.children(), removed);
                yield children.isEmpty() ? Optional.empty() : Optional.of(new Section(section.kind(), children));
            }
            case StaleWorktrees stale -> {
                List<IdleWorktree> worktrees = stale.worktrees().stream()
                        .filter(worktree -> !removed.contains(worktree.worktree())).toList();
                yield worktrees.isEmpty() ? Optional.empty() : Optional.of(new StaleWorktrees(worktrees));
            }
            case IdleWorktree idle when removed.contains(idle.worktree()) -> Optional.empty();
            default -> Optional.of(node);
        };
    }

    /** Whether the project's name contains the search text. */
    private static boolean nameMatch(String filter, String displayName) {
        return !filter.isEmpty() && contains(displayName, filter);
    }

    /**
     * The filter the project's entries are narrowed by: none when the project
     * itself matched by name (the whole project is the answer), otherwise
     * the search text.
     */
    private static String itemFilter(String filter, boolean nameMatch) {
        return nameMatch ? "" : filter;
    }

    /** The main checkout {@code workingDirectory} belongs to, if any registered or current project takes it. */
    private static Optional<Path> placement(Inputs in, List<SharedProject> local, ManagedAgentSession session) {
        Path workingDirectory = session.workingDirectory();
        Path main = in.mainRootOf().get(workingDirectory);
        if (main == null) {
            main = local.stream()
                    .map(SharedProject::root)
                    .filter(workingDirectory::startsWith)
                    .max(Comparator.comparingInt(Path::getNameCount))
                    .orElse(null);
        }
        if (main == null) {
            // Git no longer knows the folder (a worktree removed outside
            // Drydock lives at <base>/<repo>-<slug>, under no project root):
            // the main checkout the task recorded when it was started.
            main = in.recordedRoots().get(session.repositoryId());
        }
        if (main == null && in.currentWorkingRoot().isPresent()
                && workingDirectory.startsWith(in.currentWorkingRoot().get())) {
            main = in.currentMainRoot().orElse(null);
        }
        if (main == null) {
            return Optional.empty();
        }
        Path resolved = main;
        boolean registered = local.stream().anyMatch(project -> project.root().equals(resolved));
        return registered || resolved.equals(in.currentMainRoot().orElse(null)) ? Optional.of(resolved)
                : Optional.empty();
    }

    private static TaskRow row(Inputs in, Path main, ManagedAgentSession session) {
        Path directory = session.workingDirectory();
        // The row's branch is the deepest listed worktree containing the
        // session's directory, so a session started in a subdirectory still
        // shows its worktree's branch; equality is the subset case, so
        // existing exact-match rows are unchanged.
        Optional<String> branch = in.worktreesByMainRoot().getOrDefault(main, List.of()).stream()
                .filter(worktree -> directory.startsWith(worktree.path()))
                .max(Comparator.comparingInt(worktree -> worktree.path().getNameCount()))
                .flatMap(Worktree::branch);
        boolean running = in.running().contains(session.id());
        boolean resumable = !running && SessionCommands.resumable(
                Optional.ofNullable(in.resumable().get(session.id())), session.agentSessionId().isPresent());
        Optional<Host> host = Optional.ofNullable(in.hosts().get(session.id()));
        TaskPlacement placement = TaskPlacement.of(running, host.map(Host::base), host.map(Host::repo), directory,
                in.currentWorkingRoot());
        return new TaskRow(session, in.activity().getOrDefault(session.id(), Optional.empty()),
                running, branch, placement, session.readOnly(),
                running && in.missingFolders().contains(directory), resumable,
                Optional.ofNullable(in.pullRequestsBySession().get(session.id())),
                Optional.ofNullable(in.babysitBySession().get(session.id())));
    }

    /**
     * Nests every active babysitter row beneath its watched session's row,
     * wherever that row landed in {@code tasksByMain}; a babysitter whose
     * watched row was built nowhere stays unbuilt — hidden. Mutates the
     * map's lists in place, before the per-project children pass runs.
     */
    private static List<TaskRow> nestBabysitters(Map<Path, List<TaskRow>> tasksByMain,
                                                 Map<ManagedSessionId, List<TaskRow>> babysittersByWatched) {
        if (babysittersByWatched.isEmpty()) {
            return List.of();
        }
        Map<ManagedSessionId, List<TaskRow>> pending = new LinkedHashMap<>(babysittersByWatched);
        for (Map.Entry<Path, List<TaskRow>> byMain : tasksByMain.entrySet()) {
            List<TaskRow> rows = byMain.getValue();
            List<TaskRow> rebuilt = null;
            for (int i = 0; i < rows.size(); i++) {
                TaskRow row = rows.get(i);
                List<TaskRow> children = pending.remove(row.session().id());
                if (children != null) {
                    if (rebuilt == null) {
                        rebuilt = new ArrayList<>(rows);
                    }
                    rebuilt.set(i, row.withBabysitters(children));
                }
            }
            if (rebuilt != null) {
                byMain.setValue(rebuilt);
            }
        }
        // Entries left in `pending` have no visible watched session, so the
        // babysitter rows are hidden but still reserve their worktrees and
        // contribute to the owning project's running count.
        return pending.values().stream().flatMap(List::stream).toList();
    }

    private record Children(List<TaskNode> visible, List<IdleWorktree> inactive, boolean termsMatched) {
    }

    /** The row and everything nested beneath it that is running. */
    private static long runningCount(List<TaskRow> rows) {
        long count = 0;
        for (TaskRow row : rows) {
            if (row.running()) {
                count++;
            }
            count += runningCount(row.babysitters());
        }
        return count;
    }

    private static Children children(Inputs in, Path main, List<TaskRow> tasks,
                                     List<TaskRow> hiddenBabysitters, String itemFilter, boolean constrained) {
        List<TaskNode> children = new ArrayList<>();
        List<TaskRow> visibleTasks = sorted(tasks).stream()
                .filter(task -> matches(itemFilter, task))
                .toList();
        if (!visibleTasks.isEmpty()) {
            List<TaskRow> active = visibleTasks.stream().filter(TaskRow::running).toList();
            List<TaskRow> inactive = visibleTasks.stream().filter(task -> !task.running()).toList();
            List<TaskNode> sessionChildren = new ArrayList<>();
            if (!active.isEmpty() && !inactive.isEmpty()) {
                sessionChildren.add(new Section(SectionKind.ACTIVE, groupedByWorktree(active)));
                sessionChildren.add(new Section(SectionKind.INACTIVE, groupedByWorktree(inactive)));
            } else {
                sessionChildren.addAll(groupedByWorktree(visibleTasks));
            }
            children.add(new Section(SectionKind.SESSIONS, sessionChildren));
        }

        List<TaskNode> sessionlessWorktrees = new ArrayList<>();
        List<IdleWorktree> inactive = new ArrayList<>();
        List<IdleWorktree> stale = new ArrayList<>();
        // A nested babysitter occupies its detached worktree just like a
        // top-level row occupies its own: neither worktree is offered for
        // Start.
        Set<Path> occupied = new LinkedHashSet<>();
        tasks.forEach(task -> {
            occupied.add(task.session().workingDirectory());
            task.babysitters().forEach(babysitter ->
                    occupied.add(babysitter.session().workingDirectory()));
        });
        hiddenBabysitters.forEach(babysitter -> occupied.add(babysitter.session().workingDirectory()));
        for (Worktree worktree : in.worktreesByMainRoot().getOrDefault(main, List.of())) {
            if (worktree.mainCheckout() || worktree.prunable() || occupied.contains(worktree.path())) {
                continue;
            }
            String branch = worktree.branch().orElse(String.valueOf(worktree.path().getFileName()));
            Optional<Instant> lastActivity = Optional.ofNullable(in.lastActivity().get(worktree.path()));
            boolean open = in.openFolders().contains(worktree.path());
            IdleWorktree idle = new IdleWorktree(worktree.path(), branch, lastActivity, worktree.locked(), open);
            inactive.add(idle);
            if (itemFilter.isEmpty() || contains(branch, itemFilter)) {
                boolean isStale = !worktree.locked() && !open && lastActivity
                        .map(last -> last.isBefore(in.now().minus(STALE_AFTER)))
                        .orElse(false);
                if (isStale) {
                    stale.add(idle);
                } else {
                    sessionlessWorktrees.add(idle);
                }
            }
        }
        if (!stale.isEmpty()) {
            sessionlessWorktrees.add(new StaleWorktrees(stale));
        }
        // The listing also serves the session rows' branch labels and the
        // Branches section's occupancy, so a listed root is not yet an opened
        // Worktrees section: its rows (and their stale classification, which
        // needs the section's activity stamps) show only once that section's
        // own trigger opened it; until then it stays the loading husk.
        boolean worktreesShown = in.worktreeSectionRoots().contains(main)
                && in.worktreesByMainRoot().containsKey(main);
        if (in.worktreeContainers().contains(main) && !worktreesShown) {
            children.add(new Section(SectionKind.WORKTREES,
                    List.of(new TaskNode.Deferred("Loading worktrees…"))));
        } else if (worktreesShown && !sessionlessWorktrees.isEmpty()) {
            children.add(new Section(SectionKind.WORKTREES, sessionlessWorktrees));
        }
        // The Branches section: the repository's branches with their worktree
        // occupancy, served from the same gather and the same listing cadence
        // as the Worktrees section. A branch a worktree (or the main checkout)
        // holds is shown held — its start lives with the holder, git refuses
        // a second checkout — and every other branch offers a new worktree on
        // it and a sub-branch cut from it.
        BranchCatalog branches = in.branchesByMainRoot().get(main);
        if (!constrained && in.worktreeContainers().contains(main) && branches == null) {
            // Only unconstrained: a search or a pr:/issue: term must never
            // introduce a loading husk that keeps a nothing-matches project
            // row alive.
            children.add(new Section(SectionKind.BRANCHES,
                    List.of(new TaskNode.Deferred("Loading branches…"))));
        } else if (branches != null) {
            List<TaskNode> branchRows = branches.branches().stream()
                    .filter(ref -> itemFilter.isEmpty() || contains(ref.name(), itemFilter))
                    .map(ref -> (TaskNode) new BranchRow(main, ref, branches.localName(ref)))
                    .toList();
            if (!branchRows.isEmpty()) {
                children.add(new Section(SectionKind.BRANCHES, branchRows));
            }
        }
        // The Issues and Pull Requests sections render with only the search
        // text narrowing the rows inside (a project whose name matches keeps
        // all of them, as with its tasks), plus the pr:/issue: terms, which
        // always constrain their own rows. Only a section with nothing
        // configured to show is absent.
        issueChildren(in, main, itemFilter).ifPresent(issueChildren ->
                children.add(new Section(SectionKind.ISSUES, issueChildren)));
        List<PrGroups.Listing> prGroups = in.prGroupsByMainRoot().getOrDefault(main, List.of());
        if (!prGroups.isEmpty()) {
            groupedPullRequestChildren(in, main, prGroups, itemFilter).ifPresent(pullRequestChildren ->
                    children.add(new Section(SectionKind.PULL_REQUESTS, pullRequestChildren)));
        } else if (in.pullRequestContainers().contains(main) && !in.pullRequestsByMainRoot().containsKey(main)) {
            children.add(new Section(SectionKind.PULL_REQUESTS,
                    List.of(new TaskNode.Deferred(LOADING_PULL_REQUESTS))));
        } else {
            pullRequestChildren(in, main, itemFilter).ifPresent(pullRequestChildren ->
                    children.add(new Section(SectionKind.PULL_REQUESTS, pullRequestChildren)));
        }
        // A listing hit or a single eligible inbox item matching all reference
        // terms keeps the project row; the section builders already filter listing rows.
        boolean hasReferenceTerms = !in.prTerms().isEmpty() || !in.issueTerms().isEmpty();
        boolean listingMatched = (in.prTerms().isEmpty() || containsRow(children, PullRequestRow.class::isInstance))
                && (in.issueTerms().isEmpty() || containsRow(children,
                        row -> row instanceof IssueRow || row instanceof JiraIssueRow));
        boolean itemMatched = hasReferenceTerms && (visibleTasks.stream().anyMatch(task -> {
            SearchRefs.ItemRefs refs = in.sessionRefs().get(task.session().id());
            return refs != null && matchesSearchTerms(in, refs);
        }) || in.looseTaskRefsByMainRoot().getOrDefault(main, List.of()).stream()
                .filter(task -> itemFilter.isEmpty() || contains(task.title(), itemFilter))
                .anyMatch(task -> matchesSearchTerms(in, task.refs())));
        return new Children(List.copyOf(children), List.copyOf(inactive), listingMatched || itemMatched);
    }

    private static boolean matchesSearchTerms(Inputs in, SearchRefs.ItemRefs refs) {
        return SearchTerms.matchAllPullRequests(in.prTerms(), refs.pullRequests())
                && SearchTerms.matchAllIssues(in.issueTerms(), refs.issues());
    }

    /** Whether any node at any depth of the built children satisfies {@code of}. Pure. */
    private static boolean containsRow(List<? extends TaskNode> nodes, Predicate<TaskNode> of) {
        for (TaskNode node : nodes) {
            if (of.test(node)) {
                return true;
            }
            List<? extends TaskNode> nested = switch (node) {
                case Section section -> section.children();
                case ProjectRow row -> row.children();
                case GitHubNode github -> github.children();
                case JiraNode jira -> jira.children();
                case JiraGroupRow group -> group.children();
                case PrGroupRow group -> group.children();
                case AllPullRequestsRow all -> all.children();
                case WorktreeGroup group -> group.tasks();
                case TaskRow row -> row.babysitters();
                case StaleWorktrees stale -> stale.worktrees();
                case ListProblem ignored -> List.of();
                case AddCurrentProject ignored -> List.of();
                case Deferred ignored -> List.of();
                case Placeholder ignored -> List.of();
                case Ghost ignored -> List.of();
                case IdleWorktree ignored -> List.of();
                case BranchRow ignored -> List.of();
                case IssueRow ignored -> List.of();
                case JiraIssueRow ignored -> List.of();
                case PullRequestRow ignored -> List.of();
            };
            if (containsRow(nested, of)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The project's open, non-draft pull requests that no local worktree
     * already holds (via {@link RepositoryPullRequests#selectable}, which
     * also excludes drafts). Newest first; gh's own order is
     * repository-dependent.
     */
    private static Optional<List<TaskNode>> pullRequestChildren(Inputs in, Path main, String itemFilter) {
        return switch (in.pullRequestsByMainRoot().get(main)) {
            case PullRequestListing.Listed listed -> {
                List<TaskNode> rows = RepositoryPullRequests.selectable(
                                listed.pullRequests(), in.pullRequestDedupWorktrees().getOrDefault(main, List.of()))
                        .stream()
                        .filter(pullRequest -> matches(itemFilter, pullRequest)
                                && SearchTerms.matchAllPullRequests(in.prTerms(),
                                        List.of(refOf(pullRequest))))
                        .sorted(Comparator.comparingInt(OpenPullRequest::number).reversed())
                        .map(pullRequest -> (TaskNode) new PullRequestRow(main, pullRequest))
                        .toList();
                yield rows.isEmpty() ? Optional.empty() : Optional.of(rows);
            }
            case PullRequestListing.Failed failed -> Optional.of(List.of(
                    new TaskNode.ListProblem("GitHub pull requests: " + failed.message())));
            case PullRequestListing.Unsupported ignored -> Optional.empty();
            case null -> Optional.empty();
        };
    }

    /**
     * The Pull Requests section children when the project defines at least one
     * PR subgroup: each subgroup folder in definition order, followed by the
     * built-in lazy {@code All} folder.
     */
    private static Optional<List<TaskNode>> groupedPullRequestChildren(Inputs in, Path main,
                                                                       List<PrGroups.Listing> groups,
                                                                       String itemFilter) {
        List<TaskNode> children = new ArrayList<>();
        for (PrGroups.Listing listing : groups) {
            prGroupChildren(in, main, listing, itemFilter).ifPresent(children::add);
        }
        allPullRequestsChildren(in, main, itemFilter).ifPresent(children::add);
        return children.isEmpty() ? Optional.empty() : Optional.of(List.copyOf(children));
    }

    /**
     * One PR subgroup folder, or empty when unsupported or when a search
     * filter leaves it nothing to show. Mirrors {@link #jiraGroupChildren}:
     * the subgroup's name matching the filter keeps its full listing, a
     * failure stays visible as diagnostics, and an unloaded/pending subgroup
     * renders {@link #NOT_LOADED} or {@link #LOADING_PULL_REQUESTS}.
     */
    private static Optional<TaskNode> prGroupChildren(Inputs in, Path main, PrGroups.Listing listing,
                                                      String itemFilter) {
        boolean groupMatches = itemFilter.isEmpty() || contains(listing.group().name(), itemFilter);
        List<TaskNode> children = new ArrayList<>();
        PullRequestListing answer = listing.listing().orElse(null);
        switch (answer) {
            case null -> {
                if (!in.prTerms().isEmpty() || !groupMatches) {
                    return Optional.empty();
                }
                children.add(
                        in.pendingPrGroups().contains(new ListingExpansionTracker.GroupKey(main, listing.group().id()))
                                ? new TaskNode.Deferred(LOADING_PULL_REQUESTS) : new TaskNode.Placeholder(NOT_LOADED));
            }
            case PullRequestListing.Failed failed ->
                    children.add(new TaskNode.ListProblem(
                            "PR group \"" + listing.group().name() + "\": " + failed.message()));
            case PullRequestListing.Unsupported ignored -> {
                return Optional.empty();
            }
            case PullRequestListing.Listed listed -> RepositoryPullRequests.selectable(
                            listed.pullRequests(), in.pullRequestDedupWorktrees().getOrDefault(main, List.of()))
                    .stream()
                    .filter(pullRequest -> (groupMatches || matches(itemFilter, pullRequest))
                            && SearchTerms.matchAllPullRequests(in.prTerms(), List.of(refOf(pullRequest))))
                    .sorted(Comparator.comparingInt(OpenPullRequest::number).reversed())
                    .map(pullRequest -> (TaskNode) new PullRequestRow(main, pullRequest))
                    .forEach(children::add);
        }
        if (children.isEmpty() && answer instanceof PullRequestListing.Listed) {
            if (!in.prTerms().isEmpty() || !groupMatches) {
                return Optional.empty();
            }
            children.add(new TaskNode.Placeholder(NO_PULL_REQUESTS));
        }
        return Optional.of(new PrGroupRow(main, listing.group(), children));
    }

    /**
     * The built-in lazy {@code All} folder shown below PR subgroups: same
     * open, non-draft, non-checked-out listing as flat mode, fetched only when
     * the folder itself is opened.
     */
    private static Optional<TaskNode> allPullRequestsChildren(Inputs in, Path main, String itemFilter) {
        boolean nodeMatches = itemFilter.isEmpty() || contains("All", itemFilter);
        List<TaskNode> children = new ArrayList<>();
        PullRequestListing answer = in.pullRequestsByMainRoot().get(main);
        switch (answer) {
            case null -> {
                if (!in.prTerms().isEmpty() || !nodeMatches) {
                    return Optional.empty();
                }
                children.add(in.pendingAllPullRequests().contains(main)
                        ? new TaskNode.Deferred(LOADING_PULL_REQUESTS) : new TaskNode.Placeholder(NOT_LOADED));
            }
            case PullRequestListing.Failed failed ->
                    children.add(new TaskNode.ListProblem("GitHub pull requests: " + failed.message()));
            case PullRequestListing.Unsupported ignored -> {
                return Optional.empty();
            }
            case PullRequestListing.Listed listed -> RepositoryPullRequests.selectable(
                            listed.pullRequests(), in.pullRequestDedupWorktrees().getOrDefault(main, List.of()))
                    .stream()
                    .filter(pullRequest -> (nodeMatches || matches(itemFilter, pullRequest))
                            && SearchTerms.matchAllPullRequests(in.prTerms(), List.of(refOf(pullRequest))))
                    .sorted(Comparator.comparingInt(OpenPullRequest::number).reversed())
                    .map(pullRequest -> (TaskNode) new PullRequestRow(main, pullRequest))
                    .forEach(children::add);
        }
        if (children.isEmpty() && answer instanceof PullRequestListing.Listed) {
            if (!in.prTerms().isEmpty() || !nodeMatches) {
                return Optional.empty();
            }
            children.add(new TaskNode.Placeholder(NO_PULL_REQUESTS));
        }
        return Optional.of(new AllPullRequestsRow(main, children));
    }

    /** The PR's reference for the {@code pr:} terms. Pure. */
    private static SearchTerms.PrRef refOf(OpenPullRequest pullRequest) {
        return new SearchTerms.PrRef(pullRequest.number(), pullRequest.title(), pullRequest.headRefName(),
                pullRequest.author());
    }

    /**
     * The project's Issues section children: the GitHub node (or its ghost),
     * then the Jira node (or its ghost). Nothing here fetches — the nodes'
     * listings arrive only when the user opens them, and the section's own
     * expansion is pure tree state.
     *
     * <p>A GitHub issues toggle switched off shows nothing for GitHub, and
     * an absent source shows nothing at all — but an enabled-but-unusable
     * one (no detectable GitHub remote, a disabled Jira connection) shows a
     * ghost that opens that source's settings. Empty sections are never
     * emitted.</p>
     */
    private static Optional<List<TaskNode>> issueChildren(Inputs in, Path main, String itemFilter) {
        List<TaskNode> children = new ArrayList<>();
        if (in.githubGhostRoots().contains(main)) {
            children.add(new Ghost(main, GhostSource.GITHUB));
        } else if (in.githubIssueRoots().contains(main)) {
            githubNodeChildren(in, main, itemFilter)
                    .ifPresent(rows -> children.add(new GitHubNode(main, rows)));
        }
        if (in.jiraGhostRoots().contains(main)) {
            children.add(new Ghost(main, GhostSource.JIRA));
        } else if (in.jiraRoots().contains(main)) {
            jiraNodeChildren(in, main, itemFilter)
                    .ifPresent(rows -> children.add(new JiraNode(main, rows)));
        }
        if (children.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(List.copyOf(children));
    }

    /**
     * The GitHub node's children: its rows newest {@code updatedAt} first,
     * or the one child that says why there are none — never requested
     * ({@code Not loaded}), loading, failed, or GitHub's own "issues are
     * disabled" answer. A node whose search filter matches nothing inside
     * is omitted; its name matching the filter keeps the whole node (its
     * listing is the answer, as with a name-matched project).
     */
    private static Optional<List<TaskNode>> githubNodeChildren(Inputs in, Path main, String itemFilter) {
        boolean nodeMatches = itemFilter.isEmpty() || contains("GitHub", itemFilter);
        List<TaskNode> children = new ArrayList<>();
        switch (in.issuesByMainRoot().get(main)) {
            case null -> children.add(in.pendingIssueRoots().contains(main)
                    ? new TaskNode.Deferred(LOADING_ISSUES) : new TaskNode.Placeholder(NOT_LOADED));
            case IssueListing.Listed listed -> listed.issues().stream()
                    .filter(issue -> (nodeMatches || matches(itemFilter, issue))
                            && SearchTerms.matchAllIssues(in.issueTerms(),
                                    List.of(new SearchTerms.IssueRef("#" + issue.number(),
                                            Optional.of(issue.title())))))
                    .forEach(issue -> children.add(new IssueRow(main, issue)));
            case IssueListing.Failed failed ->
                    children.add(new TaskNode.ListProblem("GitHub issues: " + failed.message()));
            case IssueListing.Unsupported ignored ->
                    children.add(new TaskNode.Placeholder("Issues are disabled for this repository"));
        }
        if (children.isEmpty() && in.issuesByMainRoot().get(main) instanceof IssueListing.Listed) {
            // Terms that match nothing hide the node: "No issues" would lie
            // about a listing that has issues the terms filtered away.
            if (!in.issueTerms().isEmpty() || !nodeMatches) {
                return Optional.empty();
            }
            children.add(new TaskNode.Placeholder(NO_ISSUES));
        }
        if (children.stream().allMatch(IssueRow.class::isInstance)) {
            children.sort(Comparator.comparing((TaskNode row) -> rowUpdatedAt(row).orElse(Instant.EPOCH))
                    .reversed());
        }
        return Optional.of(List.copyOf(children));
    }

    /**
     * The Jira node's children: one node per user-defined group, in the
     * order they were defined, whatever their listings have answered — a
     * group's definition travels unfetched so it can be edited or deleted.
     * A group whose search filter matches nothing inside is omitted by
     * {@link #jiraGroupChildren}; a node whose groups are all filtered out
     * (or whose project defines none, with a filter that does not name it)
     * is omitted like any other empty row — but a filterless project with
     * no groups keeps the node with an empty-state child, the place its
     * context menu offers adding one.
     */
    private static Optional<List<TaskNode>> jiraNodeChildren(Inputs in, Path main, String itemFilter) {
        boolean nodeMatches = itemFilter.isEmpty() || contains("Jira", itemFilter);
        List<JiraGroups.Listing> groups = in.jiraGroupsByMainRoot().getOrDefault(main, List.of());
        List<TaskNode> children = groups.stream()
                .map(listing -> jiraGroupChildren(in, main, listing, itemFilter))
                .flatMap(Optional::stream)
                .toList();
        if (children.isEmpty()) {
            if (!in.issueTerms().isEmpty() || !nodeMatches) {
                return Optional.empty();
            }
            return Optional.of(List.of(new TaskNode.Placeholder("No Jira groups")));
        }
        return Optional.of(children);
    }

    /**
     * One group's node, or empty when the search filter leaves it nothing
     * to show: the group's name matching the filter keeps the whole group
     * (its query is the answer, as with a name-matched project), otherwise
     * the rows inside are filtered like any other row. A failed query
     * stays visible under any filter — its problem row is diagnostics,
     * and the same rule keeps GitHub's problem rows unfiltered.
     */
    private static Optional<TaskNode> jiraGroupChildren(Inputs in, Path main, JiraGroups.Listing listing,
                                                        String itemFilter) {
        boolean groupMatches = itemFilter.isEmpty() || contains(listing.group().name(), itemFilter);
        List<TaskNode> children = new ArrayList<>();
        switch (listing.listing().orElse(null)) {
            case null -> children.add(
                    in.pendingJiraGroups().contains(new ListingExpansionTracker.GroupKey(main, listing.group().id()))
                            ? new TaskNode.Deferred(LOADING_ISSUES) : new TaskNode.Placeholder(NOT_LOADED));
            case JiraIssueListing.Failed failed ->
                    children.add(new TaskNode.ListProblem(
                            "Jira group \"" + listing.group().name() + "\": " + failed.message()));
            case JiraIssueListing.Unsupported ignored -> { }
            case JiraIssueListing.Listed listed -> listed.issues().stream()
                    .filter(issue -> (groupMatches || matches(itemFilter, issue))
                            && SearchTerms.matchAllIssues(in.issueTerms(),
                                    List.of(new SearchTerms.IssueRef(issue.key(),
                                            Optional.of(issue.summary())))))
                    .forEach(issue -> children.add(new JiraIssueRow(main, issue)));
        }
        if (children.isEmpty() && listing.listing().orElse(null) instanceof JiraIssueListing.Listed) {
            // Terms that match nothing hide the group: "No issues" would
            // lie about a listing that has tickets the terms filtered away.
            if (!in.issueTerms().isEmpty() || !groupMatches) {
                return Optional.empty();
            }
            children.add(new TaskNode.Placeholder(NO_ISSUES));
        }
        return Optional.of(new JiraGroupRow(main, listing.group(), children));
    }

    /** The row's issue timestamp, whatever source the row came from. */
    private static Optional<Instant> rowUpdatedAt(TaskNode row) {
        return switch (row) {
            case IssueRow issue -> issue.issue().updatedAt();
            case JiraIssueRow jira -> jira.issue().updatedAt();
            default -> Optional.empty();
        };
    }

    /** Groups multiple sessions sharing a worktree; the given order decides group order and task order. */
    private static List<TaskNode> groupedByWorktree(List<TaskRow> tasks) {
        Map<Path, List<TaskRow>> byWorktree = new LinkedHashMap<>();
        for (TaskRow task : tasks) {
            byWorktree.computeIfAbsent(task.session().workingDirectory(), ignored -> new ArrayList<>()).add(task);
        }
        List<TaskNode> grouped = new ArrayList<>();
        byWorktree.forEach((worktree, rows) -> {
            if (rows.size() == 1) {
                grouped.add(rows.get(0));
            } else {
                grouped.add(new WorktreeGroup(worktree, rows.get(0).branch().orElse(String.valueOf(
                        worktree.getFileName())), rows));
            }
        });
        return grouped;
    }

    private static List<TaskRow> sorted(List<TaskRow> tasks) {
        List<TaskRow> copy = new ArrayList<>(tasks);
        copy.sort(Comparator.comparingInt(TaskTreeModel::rank)
                .thenComparing((TaskRow task) -> task.session().lastOpenedAt(), Comparator.reverseOrder()));
        return copy;
    }

    /** Needs you, then running, then the rest. */
    private static int rank(TaskRow task) {
        if (task.running() && task.activity().equals(Optional.of(SessionActivity.NEEDS_ATTENTION))) {
            return 0;
        }
        return task.running() ? 1 : 2;
    }

    private static boolean matches(String filter, TaskRow task) {
        return filter.isEmpty() || contains(task.session().displayName(), filter)
                || task.branch().map(branch -> contains(branch, filter)).orElse(false)
                // A hit on a nested babysitter keeps its watched row, as a
                // listing hit keeps its container: the nested row is only
                // ever reachable through it.
                || task.babysitters().stream().anyMatch(babysitter -> matches(filter, babysitter));
    }

    private static boolean matches(String filter, OpenIssue issue) {
        return filter.isEmpty() || contains(issue.title(), filter)
                || contains("#" + issue.number(), filter)
                || issue.labels().stream().anyMatch(label -> contains(label, filter));
    }

    private static boolean matches(String filter, OpenPullRequest pullRequest) {
        return filter.isEmpty() || contains(pullRequest.title(), filter)
                || contains("#" + pullRequest.number(), filter)
                || contains(pullRequest.headRefName(), filter);
    }

    /** A Jira row matches on its key, its summary or any label, case-insensitively. */
    private static boolean matches(String filter, JiraIssue issue) {
        return filter.isEmpty() || contains(issue.key(), filter)
                || contains(issue.summary(), filter)
                || issue.labels().stream().anyMatch(label -> contains(label, filter));
    }

    private static boolean contains(String text, String filter) {
        return text.toLowerCase(Locale.ROOT).contains(filter.toLowerCase(Locale.ROOT));
    }
}
