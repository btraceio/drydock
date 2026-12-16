package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.agent.api.AgentRegistry;
import app.drydock.domain.Repository;
import app.drydock.domain.RepositoryId;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.domain.RepositoryCatalog;
import app.drydock.intellij.actions.SessionDialogs;
import app.drydock.delayedtasks.NewDelayedTaskDialog;
import app.drydock.delayedtasks.SharedProjectResolver;
import app.drydock.delayedtasks.TaskStoreWatcher.WatchedSnapshot;
import app.drydock.projects.SharedProject;
import app.drydock.intellij.tasks.NewTaskPlan;
import app.drydock.intellij.tasks.TaskNode.AllPullRequestsRow;
import app.drydock.intellij.tasks.TaskNode.GitHubNode;
import app.drydock.intellij.tasks.TaskNode.Ghost;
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
import app.drydock.intellij.tasks.TaskNode.BranchRow;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.util.IconLoader;
import com.intellij.ui.tree.StructureTreeModel;

import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The pure mapping surface of {@link TaskTreePanel}: what a selection can
 * target (the New Task target, the Project Window gate, the review
 * entries), how rows map onto Swing nodes and the tree's expansions, and
 * the cached-catalog reads the background pass shares. Split from the
 * panel (behaviour-preserving), which keeps delegating entry points for
 * its callers; nothing here reads Swing state, and the reads it does make
 * are the ones its javadocs name.
 */
final class TaskTreeMapping {

    private TaskTreeMapping() {
    }

/**
 * The context-menu items whose actions this panel itself provides, as
 * opposed to {@link TaskActions}; the constructor's {@code menuActions}
 * puts cover exactly these. Pure — the seam the menu-coverage test
 * reads, so no {@link TaskMenu} item can be left without an action
 * behind it.
 */
static Set<TaskMenu.Item> panelMenuItems() {
    return EnumSet.of(TaskMenu.Item.NEW_TASK, TaskMenu.Item.NEW_TASK_IN_MAIN,
            TaskMenu.Item.OPEN_MAIN_CHECKOUT,
            TaskMenu.Item.NEW_TASK_ON_BRANCH, TaskMenu.Item.NEW_TASK_ON_BRANCH_OWN_WINDOW,
            TaskMenu.Item.START_SUB_BRANCH,
            TaskMenu.Item.OPEN_IN_GITHUB, TaskMenu.Item.OPEN_IN_JIRA, TaskMenu.Item.OPEN_MIRRORED_TASK,
            TaskMenu.Item.OPEN_PULL_REQUEST, TaskMenu.Item.OPEN_GITHUB_TICKETS, TaskMenu.Item.OPEN_JIRA_TICKETS,
            TaskMenu.Item.SHOW_TASK, TaskMenu.Item.SHOW_PULL_REQUEST, TaskMenu.Item.SHOW_SESSION,
            TaskMenu.Item.OPEN_IN_WORKBENCH, TaskMenu.Item.RESOLVE_CONFLICTS,
            TaskMenu.Item.QUICK_REVIEW, TaskMenu.Item.REVIEW, TaskMenu.Item.REVIEW_IN_SPHINX,
            TaskMenu.Item.TEND_TO_ISSUE, TaskMenu.Item.IMPLEMENT, TaskMenu.Item.TRIAGE, TaskMenu.Item.PROCESS_BACKLOG, TaskMenu.Item.CANCEL_BACKLOG,
            TaskMenu.Item.REPOSITORY_SETTINGS,
            TaskMenu.Item.ADD_JIRA_GROUP, TaskMenu.Item.EDIT_JIRA_GROUP, TaskMenu.Item.DELETE_JIRA_GROUP,
            TaskMenu.Item.ADD_PR_GROUP, TaskMenu.Item.EDIT_PR_GROUP, TaskMenu.Item.DELETE_PR_GROUP,
            TaskMenu.Item.REFRESH, TaskMenu.Item.FOCUS_PROJECT, TaskMenu.Item.CLEANUP_MERGED_TASKS);
}
/** The main checkout of the project row at or above {@code path}. */
static Optional<Path> projectRootOf(TreePath path) {
    return projectRowOf(path).map(row -> row.project().root());
}
/** The project row at or above {@code path}. */
static Optional<ProjectRow> projectRowOf(TreePath path) {
    for (TreePath at = path; at != null; at = at.getParentPath()) {
        if (at.getLastPathComponent() instanceof DefaultMutableTreeNode node
                && node.getUserObject() instanceof ProjectRow row) {
            return Optional.of(row);
        }
    }
    return Optional.empty();
}
/**
 * The worktree a new task would join from {@code node}: a group's or an
 * idle worktree's, or a task's own when it works in a linked worktree
 * (not the main checkout at {@code mainRoot}).
 */
private static Optional<NewTaskPlan.FixedWorktree> worktreeOf(TaskNode node, Path mainRoot) {
    return switch (node) {
        case WorktreeGroup group -> Optional.of(new NewTaskPlan.FixedWorktree(group.worktree(), group.branch()));
        case IdleWorktree idle -> Optional.of(new NewTaskPlan.FixedWorktree(idle.worktree(), idle.branch()));
        case TaskNode.BranchRow branch when branch.held() ->
                Optional.of(new NewTaskPlan.FixedWorktree(branch.branch().checkedOutAt().orElseThrow(),
                        branch.worktreeBranch()));
        case TaskRow task when task.branch().isPresent() && !task.session().workingDirectory().equals(mainRoot) ->
                Optional.of(new NewTaskPlan.FixedWorktree(task.session().workingDirectory(), task.branch().get()));
        case null, default -> Optional.empty();
    };
}
/** The GitHub issue pages the selected session's tasks mirror; empty for any other row. */
static List<String> selectedGithubTickets(AnActionEvent e) {
    return e.getData(TaskTreePanel.SELECTED_NODE) instanceof TaskRow row
            ? TaskMenu.githubIssuesOf(TaskMirroring.mirrorsOfSession(row.session().id().toString()))
            : List.of();
}
/** The Jira ticket pages the selected session's tasks mirror; empty for any other row. */
static List<String> selectedJiraTickets(AnActionEvent e) {
    return e.getData(TaskTreePanel.SELECTED_NODE) instanceof TaskRow row
            ? TaskMenu.jiraTicketsOf(TaskMirroring.mirrorsOfSession(row.session().id().toString()))
            : List.of();
}
/**
 * The Project Window entry's row gate: a project row of a local project
 * whose folder the tree's last pass found present, or one of that
 * project's session rows under the same gate — the session belongs to a
 * project, and the window that opens is the project's main checkout, not
 * the session's worktree. A remote project's root is a placeholder no
 * IDE window can open, and a folder-present answer is re-checked at
 * the click. Pure, so the gate is testable without the action system.
 */
static boolean offersProjectWindow(TaskNode node, SharedProject project) {
    if (project == null || project.isRemote()) {
        return false;
    }
    return switch (node) {
        case ProjectRow row -> !row.folderMissing();
        case TaskRow task -> !task.folderMissing();
        case null, default -> false;
    };
}
    /**
     * The target of the tree's single context-menu New Task action. A
     * project row targets that registered project, while a worktree row (or
     * a task inside a linked worktree) additionally fixes the dialog to that
     * worktree. A task in the main checkout still targets its registered
     * project, but keeps the normal new-task choices so the main-checkout
     * writer warning cannot be bypassed through EXISTING_WORKTREE mode.
     *
     * <p>The tool-window toolbar and global shortcut deliberately do not use
     * this seam: they continue to target the currently open project.</p>
     */
    static Optional<NewTaskTarget> newTaskTarget(TaskNode node, Path mainRoot) {
        if (mainRoot == null) {
            return Optional.empty();
        }
        return switch (node) {
            case ProjectRow ignored -> Optional.of(new NewTaskTarget(mainRoot, Optional.empty()));
            case WorktreeGroup ignored -> Optional.of(new NewTaskTarget(mainRoot, worktreeOf(node, mainRoot)));
            case IdleWorktree ignored -> Optional.of(new NewTaskTarget(mainRoot, worktreeOf(node, mainRoot)));
            // A held branch's New Task is fixed to its worktree; a free one
            // targets the project — its own starts are the branch menu's.
            case TaskNode.BranchRow ignored -> Optional.of(new NewTaskTarget(mainRoot, worktreeOf(node, mainRoot)));
            case TaskRow ignored -> Optional.of(new NewTaskTarget(mainRoot, worktreeOf(node, mainRoot)));
            case IssueRow ignoredIssue -> Optional.empty();
            case JiraIssueRow ignored -> Optional.empty();
            case PullRequestRow ignoredPullRequest -> Optional.empty();
            case null, default -> Optional.empty();
        };
    }
record NewTaskTarget(Path mainRoot, Optional<NewTaskPlan.FixedWorktree> fixedWorktree) {
}
/** The registered project's display name for {@code mainRoot}, else the folder's name. */
static String repositoryName(Path mainRoot) {
    return DrydockPluginService.getInstance().sharedProjects().byRoot(mainRoot)
            .map(SharedProject::displayName)
            .orElseGet(() -> String.valueOf(mainRoot.getFileName()));
}
/**
 * The quick review action's label: the remembered starting model of the
 * harness the review will launch, or "default" when none was picked yet.
 * Reads in-memory state only (a precomputed canonical-root map, the state
 * store's repositories, the registry's init-time answers) — never git,
 * never the disk — because {@code update} runs on every selection change;
 * a root not yet mapped reads "default" until the next rebuild. Pure; any
 * thread. {@code registry} may be {@code null} only when {@code mainRoot} is.
 */
static String quickReviewLabel(Map<Path, RepositoryId> idsByRoot, List<Repository> repositories,
                               AgentRegistry registry, Path mainRoot) {
    if (mainRoot == null) {
        return "Review (default)";
    }
    Optional<Repository> repository = repositoryAt(idsByRoot, repositories, mainRoot);
    String model = reviewAgent(registry, repository)
            // The model the review will actually launch with: last-used, else
            // the harness's own default suggestion -- the same resolution
            // WorktreeReview launches with, so the label never lies.
            .flatMap(kind -> repository.flatMap(r -> r.settings().lastUsedModel(kind))
                    .or(() -> registry.defaultModel(kind)))
            .orElse("default");
    return "Review (" + model + ")";
}
/**
 * Whether the repository's default harness reaches the sphinx plugin —
 * the same in-memory reads {@code quickReviewLabel} builds on, never git
 * and never a fresh probe ({@code AgentRegistry#sphinxReview} reads its
 * init-time snapshot). {@code null} root or an unknown repository reads
 * as unavailable — absent must not look like offered. Pure; any thread.
 */
static boolean sphinxAvailable(Map<Path, RepositoryId> idsByRoot, List<Repository> repositories,
                               AgentRegistry registry, Path mainRoot) {
    if (mainRoot == null) {
        return false;
    }
    Optional<Repository> repository = repositoryAt(idsByRoot, repositories, mainRoot);
    return reviewAgent(registry, repository).flatMap(registry::sphinxReview).isPresent();
}
/**
 * The repository recorded for canonical {@code mainRoot}: its id from the
 * precomputed map ({@code mainRoot} is already canonical, see
 * TaskTreeInputs.gather), its settings from {@code repositories}.
 */
private static Optional<Repository> repositoryAt(Map<Path, RepositoryId> idsByRoot,
                                                 List<Repository> repositories, Path mainRoot) {
    RepositoryId id = idsByRoot.get(mainRoot);
    return id == null ? Optional.empty()
            : repositories.stream().filter(r -> r.id().equals(id)).findFirst();
}
/** The harness a review of {@code repository} launches: its default agent, never the terminal. */
private static Optional<AgentKind> reviewAgent(AgentRegistry registry, Optional<Repository> repository) {
    return PullRequestReview.selectReviewAgent(
            SessionDialogs.defaultAgent(registry, repository.flatMap(r -> r.settings().lastUsedAgent())),
            registry::isAvailable);
}
/**
 * The registered project's display name, else the folder's -- the name
 * a saved task registers under (T19a's rule, D2). Lexical, never a
 * canonicalizing probe: the caller already canonicalized off the EDT.
 * Public: the dialog flows ({@link TaskDialogFlows}) name the unregistered
 * default choice with it.
 */
public static String repositoryDisplayName(DrydockPluginService plugin, Path root) {
    return plugin.sharedProjects().byRoot(root).map(SharedProject::displayName)
            .orElseGet(() -> String.valueOf(root.getFileName()));
}
/** The live catalog as the picker's project-slug mapping (P2), the same
 * projection the task layer applies (T17a): read once from memory. */
private static Function<RepositoryId, String> taskSlugs(DrydockPluginService plugin) {
    Map<RepositoryId, String> displayNames = TaskLayer.displayNamesByRepository(plugin);
    return repository -> TaskLayer.slugOf(displayNames.get(repository));
}
/**
 * The Tasks node's completion dispatch (T20a): what one ACCEPTED dialog
 * result does, and the only thing the flow ever does with one -- a save
 * through the production saveTask core. A canceled dialog answers no
 * accepted result, so NO plan is built and NOTHING is written (P5's
 * zero-write). Pure; the dialog's own behavior is the platform fixture's.
 * Public: the dialog flows ({@link TaskDialogFlows}) dispatch through it.
 */
public static Optional<app.drydock.tasks.NewTaskPlan> savedTaskPlan(
        Optional<NewDelayedTaskDialog.Result> accepted, Path projectRoot, String projectName) {
    return accepted.map(result -> new app.drydock.tasks.NewTaskPlan(result.title(), result.body(),
            result.after(), result.doneBy(), result.priority(), projectRoot, projectName));
}
/**
 * Each recorded repository's project main checkout: its canonical root,
 * or the main checkout of the worktree that root is. Pure.
 */
static Map<RepositoryId, Path> taskProjectRoots(Map<RepositoryId, Path> roots, Map<Path, Path> mainRootOf) {
    Map<RepositoryId, Path> out = new LinkedHashMap<>();
    roots.forEach((repository, root) -> out.put(repository, mainRootOf.getOrDefault(root, root)));
    return out;
}
/** Background only: canonicalizes every recorded repository root (filesystem IO). */
static Map<Path, RepositoryId> repositoryIdsByRoot(DrydockPluginService plugin) {
    Map<Path, RepositoryId> byRoot = new LinkedHashMap<>();
    for (Repository repository : plugin.stateStore().state().repositories()) {
        byRoot.putIfAbsent(RepositoryCatalog.canonicalize(repository.root()), repository.id());
    }
    return Map.copyOf(byRoot);
}
/**
 * Pure: a project row's "N issues · M PRs" from its loaded sections, the
 * parts that answered. An Issues section holding only not-set-up sources
 * says nothing.
 */
static Optional<String> projectMeta(ProjectRow row) {
    Optional<String> issues = Optional.empty();
    Optional<String> pullRequests = Optional.empty();
    for (TaskNode child : row.children()) {
        if (child instanceof Section section && section.kind() == SectionKind.ISSUES
                && !section.children().stream().allMatch(TaskNode.Ghost.class::isInstance)) {
            // Sources that are not set up list nothing: that is no answer, not "0 issues".
            issues = TaskTreeRenderer.sectionCountBadge(section)
                    .map(count -> count + (count.equals("1") ? " issue" : " issues"));
        } else if (child instanceof Section section && section.kind() == SectionKind.PULL_REQUESTS) {
            pullRequests = TaskTreeRenderer.sectionCountBadge(section)
                    .map(count -> count + (count.equals("1") ? " PR" : " PRs"));
        }
    }
    List<String> parts = new ArrayList<>();
    issues.ifPresent(parts::add);
    pullRequests.ifPresent(parts::add);
    return parts.isEmpty() ? Optional.empty() : Optional.of(String.join(" · ", parts));
}
/**
 * Whether an issues container node (the GitHub node, the Jira node, a
 * Jira group) expands: only after the user opened it here — a rebuild
 * re-collapses nothing the user had open, and no view opens any of
 * them for free (issues are strictly lazy). Pure.
 */
static boolean expandsIssuesNode(boolean requested) {
    return requested;
}
/**
 * The panel's restoration walk: expands, through {@code expand}, every
 * lazy section or Jira group the user's requests open, and every eager
 * node whose ancestor chain is already expanded — each node first,
 * children in order. The project root of a node is its nearest project
 * row's main root, carried down the walk; a section or group with none
 * never expands, in any view. Static and panel-free (the side effect is
 * the {@code expand} callback) so the tests can walk a model tree
 * without a live project.
 *
 * <p>The always-eager nodes (the stale-worktrees and multi-task
 * worktree groups) carry no record — ungated, restoring the stale group
 * under a Worktrees section the user never opened forced that section
 * open, so opening Branches appeared to open Worktrees too. A recorded
 * node keeps the other contract: its expansion reopens its collapsed
 * ancestors through {@code expandPath}, so a recorded Jira group under a
 * collapsed section still comes back open.</p>
 */
static void restoreExpansions(DefaultMutableTreeNode node, TreePath path, Path projectRoot,
                              boolean ancestorsExpanded,
                              ListingExpansionTracker expansions, Consumer<TreePath> expand) {
    Object value = node.getUserObject();
    Path root = value instanceof ProjectRow row ? row.project().root() : projectRoot;
    boolean expanded = switch (value) {
        case null -> false;
        case ProjectRow ignored -> root != null && expansions.requestedProjects().contains(root);
        case WorktreeGroup ignored -> true;
        case StaleWorktrees ignored -> true;
        case Section section -> switch (section.kind()) {
            case SESSIONS, ACTIVE, INACTIVE, REVIEWS -> true;
            case WORKTREES -> root != null
                    && expansions.requested(SectionKind.WORKTREES).contains(root);
            case BRANCHES -> root != null
                    && expansions.requested(SectionKind.BRANCHES).contains(root);
            case ISSUES -> root != null
                    && expansions.requestedIssueSections().contains(root);
            case PULL_REQUESTS -> root != null
                    && expansions.requested(SectionKind.PULL_REQUESTS).contains(root);
        };
        case GitHubNode ignored -> root != null
                && expandsIssuesNode(expansions.requestedGitHubIssues().contains(root));
        case JiraNode ignored -> root != null
                && expandsIssuesNode(expansions.requestedJiraNodes().contains(root));
        case JiraGroupRow group -> root != null && expandsIssuesNode(
                expansions.requestedJiraGroups().contains(
                        new ListingExpansionTracker.GroupKey(root, group.group().id())));
        case PrGroupRow group -> root != null
                && expansions.requestedPrGroups().contains(
                        new ListingExpansionTracker.GroupKey(root, group.group().id()));
        case AllPullRequestsRow ignored -> root != null
                && expansions.requestedAllPullRequests().contains(root);
        default -> false;
    };
    // The always-eager nodes carry no user record: they may fill an
    // already-open chain, never force a collapsed one open. Everything
    // else expands on a record, whose expansion reopens its ancestors.
    boolean eager = value instanceof WorktreeGroup || value instanceof StaleWorktrees;
    boolean visibleBelow = (expanded && !eager) || (expanded && ancestorsExpanded)
            || (value == null && ancestorsExpanded);
    if (expanded && visibleBelow) {
        expand.accept(path);
    }
    for (int i = 0; i < node.getChildCount(); i++) {
        DefaultMutableTreeNode child = (DefaultMutableTreeNode) node.getChildAt(i);
        restoreExpansions(child, path.pathByAddingChild(child), root, visibleBelow, expansions, expand);
    }
}
/** The Projects tree's empty text for the search text it was built with. Pure. */
static String emptyText(String treeText) {
    return treeText.isBlank() ? "No projects yet. Start a task with ＋ to add this one."
            : "No project matches the search.";
}
/**
 * The Swing node of one model node, attaching every child a folder node
 * holds (a project, a section, a worktree, an issues container, a Jira
 * group) and every nested babysitter a watched session row carries — a
 * node whose children are never attached is a leaf the tree cannot
 * expand, however expandable the model says it is. Package-private so
 * the dispatch tests can assert the mapping directly.
 */
static DefaultMutableTreeNode treeNode(TaskNode node) {
    DefaultMutableTreeNode treeNode = new DefaultMutableTreeNode(node);
    List<? extends TaskNode> children = switch (node) {
        case ProjectRow project -> project.children();
        case Section section -> section.children();
        case StaleWorktrees stale -> stale.worktrees();
        case WorktreeGroup group -> group.tasks();
        case TaskRow row -> row.babysitters();
        case JiraGroupRow group -> group.children();
        case PrGroupRow group -> group.children();
        case AllPullRequestsRow all -> all.children();
        case GitHubNode github -> github.children();
        case JiraNode jira -> jira.children();
        default -> List.of();
    };
    children.forEach(child -> treeNode.add(treeNode(child)));
    return treeNode;
}
/** Compares paths already canonicalized during gathering; absent paths are never this window's worktree. */
static boolean isHolder(Optional<Path> root, Optional<Path> holder) {
    return root.isPresent() && holder.isPresent() && root.get().equals(holder.get());
}
/** The display name of the project row above {@code path}. */
static Optional<String> repoOf(TreePath path) {
    for (Object component : path.getPath()) {
        if (((DefaultMutableTreeNode) component).getUserObject() instanceof ProjectRow row) {
            return Optional.of(row.project().displayName());
        }
    }
    return Optional.empty();
}
/** Depth-first search of the tree's Swing nodes for one the matcher accepts. */
static Optional<TreePath> findPath(DefaultMutableTreeNode node, Predicate<Object> match) {
    if (match.test(node.getUserObject())) {
        return Optional.of(new TreePath(node.getPath()));
    }
    for (int i = 0; i < node.getChildCount(); i++) {
        Optional<TreePath> found = findPath((DefaultMutableTreeNode) node.getChildAt(i), match);
        if (found.isPresent()) {
            return found;
        }
    }
    return Optional.empty();
}
/** The task service's cached watched snapshot; null before the first publication. */
static WatchedSnapshot watchedSnapshot() {
    return DrydockPluginService.getInstance().taskService().watchedSnapshot();
}
/** Background only: each recorded repository's canonical root (filesystem IO). */
static Map<RepositoryId, Path> repositoryRoots(DrydockPluginService plugin) {
    Map<RepositoryId, Path> roots = new LinkedHashMap<>();
    for (Repository repository : plugin.stateStore().state().repositories()) {
        roots.putIfAbsent(repository.id(), RepositoryCatalog.canonicalize(repository.root()));
    }
    // Tasks are filed under the SHARED registry's id (the id the task tools stamp at
    // creation), so the task-to-project mapping needs both registries' ids for the
    // same checkout, or the MCP-created tasks associate with no project and no dir.
    for (SharedProject project : plugin.sharedProjects().projects()) {
        if (!project.isRemote()) {
            roots.putIfAbsent(project.id(), RepositoryCatalog.canonicalize(project.root()));
        }
    }
    return roots;
}
}
