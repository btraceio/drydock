package app.drydock.intellij.tasks;

import app.drydock.delayedtasks.TaskStoreWatcher.WatchedSnapshot;
import app.drydock.domain.RepositoryId;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.tasks.DelayedTaskRows;
import app.drydock.intellij.tasks.TaskNode.ProjectRow;
import app.drydock.intellij.tasks.TaskNode.Section;
import app.drydock.intellij.tasks.TaskNode.WorktreeGroup;
import app.drydock.intellij.tasks.TaskNode.TaskRow;
import app.drydock.delayedtasks.SharedProjectResolver;
import app.drydock.tasks.TaskNode.DelayedTaskRow;
import app.drydock.tasks.TaskNode.TasksSection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The delayed-task layer of one rebuild (T17a): the section rows for
 * the tasks no session row claims, and the children each session row
 * gains. Pure data; empty when the service has published no snapshot
 * yet (the session-only input).
 */
record TaskLayer(List<TasksSection> sections,
                 Map<String, List<app.drydock.tasks.TaskNode.DelayedTaskRow>> attachedBySession) {

    static final TaskLayer EMPTY = new TaskLayer(List.of(), Map.of());

    TaskLayer {
        sections = List.copyOf(sections);
        attachedBySession = Map.copyOf(attachedBySession);
    }

    /**
     * The delayed-task layer of one rebuild (T17a): a PURE derivation over
     * the T15a rows -- the snapshot is the service's cached publication,
     * the session rows are what the existing model built, the clock is
     * injected; no file, catalog or clock is read here. Every task whose
     * stored sessions name a session row this tree shows becomes that
     * row's child (D10); the others form the Tasks section (D9). The
     * session rows themselves pass through unchanged.
     */
    static TaskLayer taskLayer(List<TaskNode> nodes, Optional<WatchedSnapshot> tasks, Set<String> liveSessionIds,
                               Map<RepositoryId, String> displayNames, Instant now) {
        return taskLayer(nodes, tasks, liveSessionIds, displayNames, now,
                tasks.map(snapshot -> linkedTaskRows(nodes, snapshot, liveSessionIds, displayNames, now))
                        .orElse(List.of()));
    }

    static TaskLayer taskLayer(List<TaskNode> nodes, Optional<WatchedSnapshot> tasks, Set<String> liveSessionIds,
                               Map<RepositoryId, String> displayNames, Instant now,
                               List<DelayedTaskRow> linkedRows) {
        if (tasks.isEmpty()) {
            return TaskLayer.EMPTY;
        }
        Set<String> shown = sessionRowsOf(nodes).keySet();
        Map<String, List<DelayedTaskRow>> attached = new LinkedHashMap<>();
        List<DelayedTaskRow> unattached = new ArrayList<>();
        for (DelayedTaskRow linked : linkedRows) {
            DelayedTaskRows.attachedSession(linked, shown).ifPresentOrElse(
                    session -> attached.computeIfAbsent(session, any -> new ArrayList<>()).add(linked),
                    () -> unattached.add(linked));
        }
        Map<String, List<DelayedTaskRow>> bySession = new LinkedHashMap<>();
        attached.forEach((session, rows) -> {
            List<DelayedTaskRow> children = DelayedTaskRows.active(rows);
            if (!children.isEmpty()) {
                bySession.put(session, children);
            }
        });
        // Terminal tasks are not in the layer (D9): the section holds the active ones.
        List<DelayedTaskRow> sectionRows = DelayedTaskRows.active(unattached);
        List<TasksSection> sections = sectionRows.isEmpty() ? List.of()
                : List.of(new TasksSection("Tasks",
                        sectionRows.stream().map(row -> (app.drydock.tasks.TaskNode) row).toList()));
        return new TaskLayer(sections, bySession);
    }

    /**
     * Every task row of {@code tasks}, terminal ones included, in
     * {@link DelayedTaskRows#sorted} order, each carrying its pull request
     * when the tree's PR rows hold it: resolved within the task's own
     * project, by the head branch that is the task's stacked branch, else a
     * stored session's current branch (memory only, the same rule TaskLinks
     * resolves the jumps by). The PR row's own record is carried verbatim --
     * no state is fabricated. Pure.
     */
    static List<DelayedTaskRow> linkedTaskRows(List<TaskNode> nodes,
            WatchedSnapshot tasks, Set<String> liveSessionIds, Map<RepositoryId, String> displayNames, Instant now) {
        Function<RepositoryId, String> slugs = repository -> slugOf(displayNames.get(repository));
        // The PR index over the tree's own rows, built once for the whole
        // layer: one walk of the displayed nodes, however many task rows
        // name a pull request.
        TaskLinks.PrIndex prIndex = TaskLinks.PrIndex.of(nodes);
        return DelayedTaskRows.sorted(DelayedTaskRows.rows(tasks, liveSessionIds, slugs, now)).stream()
                .map(row -> TaskLinks.pullRequestOf(row, prIndex)
                        .map(pr -> row.withPullRequest(pr.pullRequest()))
                        .orElse(row))
                .toList();
    }

    /**
     * Every session row in the built tree, by session id string (T17a):
     * the tree's own row identity, which D10's membership uses and the
     * rebuild's restore keys on. Pure.
     */
    static Map<String, TaskRow> sessionRowsOf(List<TaskNode> nodes) {
        Map<String, TaskRow> rows = new LinkedHashMap<>();
        sessionRowsOf(nodes, rows);
        return rows;
    }

    private static void sessionRowsOf(List<TaskNode> nodes, Map<String, TaskRow> rows) {
        for (TaskNode node : nodes) {
            switch (node) {
                case ProjectRow project -> sessionRowsOf(project.children(), rows);
                case Section section -> sessionRowsOf(section.children(), rows);
                case WorktreeGroup group -> group.tasks().forEach(task -> collectSessionRows(task, rows));
                case TaskRow task -> collectSessionRows(task, rows);
                default -> {
                }
            }
        }
    }

    /** The row and every babysitter nested beneath it. */
    private static void collectSessionRows(TaskRow row, Map<String, TaskRow> rows) {
        rows.putIfAbsent(row.session().id().toString(), row);
        row.babysitters().forEach(babysitter -> collectSessionRows(babysitter, rows));
    }

    /**
     * The live repository catalog as the task layer sees it (T17a): each
     * repository's display name, from the in-memory state, once per
     * background pass. No I/O. The mapping is the dual-registry one
     * ({@link SharedProjectResolver#displayNames}): the task tools stamp
     * created tasks with the SHARED registry's id, so a mapping of the
     * install catalog alone leaves every MCP-created task unnamed.
     */
    public static Map<RepositoryId, String> displayNamesByRepository(DrydockPluginService plugin) {
        return SharedProjectResolver.displayNames(plugin.sharedProjects().projects(),
                plugin.stateStore() == null ? List.of() : plugin.stateStore().state().repositories());
    }

    /**
     * The display-name slug (P2, T17a): the same projection the task
     * service and the goto-declaration handler apply (both private);
     * lowercase letters, digits and inner hyphens, capped at 60. Pure.
     * Public: the dialog flows ({@link TaskDialogFlows}) build their
     * prerequisite index's slug mapping with it.
     */
    public static String slugOf(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        StringBuilder out = new StringBuilder(61);
        for (int i = 0; i < name.length() && out.length() < 60; i++) {
            char c = Character.toLowerCase(name.charAt(i));
            if (c >= 'a' && c <= 'z' || c >= '0' && c <= '9') {
                out.append(c);
            } else if (out.length() > 0 && out.charAt(out.length() - 1) != '-') {
                out.append('-');
            }
        }
        int length = out.length();
        if (length > 0 && out.charAt(length - 1) == '-') {
            out.setLength(length - 1);
        }
        return out.isEmpty() ? null : out.toString();
    }
}
