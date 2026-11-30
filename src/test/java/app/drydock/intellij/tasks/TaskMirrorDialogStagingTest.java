package app.drydock.intellij.tasks;

import app.drydock.domain.RepositoryId;
import app.drydock.tasks.TaskDocument;
import app.drydock.tasks.TaskGraph;
import app.drydock.tasks.TaskId;
import app.drydock.tasks.TaskMirror;
import app.drydock.tasks.TaskMirrorPlan;
import app.drydock.tasks.TaskMirrorPlan.Disposition;
import app.drydock.tasks.TaskMirrorRun.Destination;
import app.drydock.tasks.TaskMirrorRun.Proposal;
import app.drydock.tasks.TaskSnapshot;
import app.drydock.tasks.TaskStatus;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The confirmation's capture-only staging model: which projects hold a selected
 * task and so never get a "skip this prerequisite project" box. Pure: real plan
 * values, no dialog shown.
 */
class TaskMirrorDialogStagingTest {

    private final RepositoryId first = RepositoryId.newId();
    private final RepositoryId second = RepositoryId.newId();
    private final List<TaskDocument> docs = new ArrayList<>();

    private TaskDocument add(String id, RepositoryId repository, List<String> mirrors, String... after) {
        TaskDocument doc = new TaskDocument(TaskId.of(id), repository, "T " + id, TaskStatus.OPEN, null,
                Optional.empty(), List.of(after), List.of(), mirrors, Optional.empty(), "", "body " + id);
        docs.add(doc);
        return doc;
    }

    private Proposal batch(Map<TaskId, String> selected, Map<TaskId, String> unavailable,
                           Map<TaskId, Destination> destinations) {
        Map<TaskId, TaskDocument> byId = new LinkedHashMap<>();
        docs.forEach(d -> byId.put(d.id(), d));
        TaskSnapshot snapshot = new TaskSnapshot(docs, List.of(first, second), byId, Map.of(), List.of(),
                List.of());
        TaskMirrorPlan plan = TaskMirrorPlan.batch(snapshot, TaskGraph.of(snapshot, r -> "main"), selected,
                unavailable);
        Map<TaskId, Disposition> dispositions = new LinkedHashMap<>();
        Map<TaskId, String> skipped = plan.batch().orElseThrow().skipped();
        for (TaskDocument doc : plan.order()) {
            // Like the preparation: a skipped selection gets no disposition and no destination.
            if (skipped.containsKey(doc.id())) continue;
            dispositions.put(doc.id(), Disposition.forMirrors(doc.mirrors(), TaskMirror.Kind.GITHUB));
        }
        return new Proposal(TaskMirror.Kind.GITHUB, plan.withDispositions(dispositions), destinations, Map.of());
    }

    private static Destination dest(String project) {
        return new Destination(project, "GitHub repository " + project, null);
    }

    private static Map<TaskId, String> selected(String... ids) {
        Map<TaskId, String> map = new LinkedHashMap<>();
        for (String id : ids) map.put(TaskId.of(id), "T " + id);
        return map;
    }

    @Test
    void aReusedSelectionKeepsItsProjectFromOfferingASkip() {
        add("reused", first, List.of("https://github.com/o/r/issues/1"));
        add("base", first, List.of());
        add("top", second, List.of(), "base");
        // A reused GitHub task carries no destination of its own.
        Map<TaskId, Destination> destinations = new LinkedHashMap<>();
        destinations.put(TaskId.of("base"), dest("p1"));
        destinations.put(TaskId.of("top"), dest("p2"));
        TaskMirrorDialog.Staging staging = new TaskMirrorDialog.Staging(
                batch(selected("reused", "top"), Map.of(), destinations), Map.of());

        assertEquals(List.of("p1", "p2"), staging.createProjects());
        assertEquals(Set.of("p1", "p2"), staging.rootProjects());
    }

    @Test
    void anUnavailableSelectionReachedFromAnotherRootKeepsItsProjectFromOfferingASkip() {
        add("blocked", first, List.of());
        add("base", first, List.of());
        add("top", second, List.of(), "blocked", "base");
        Map<TaskId, Destination> destinations = new LinkedHashMap<>();
        destinations.put(TaskId.of("base"), dest("p1"));
        destinations.put(TaskId.of("top"), dest("p2"));
        TaskId blocked = TaskId.of("blocked");
        TaskMirrorDialog.Staging staging = new TaskMirrorDialog.Staging(
                batch(selected("blocked", "top"), Map.of(blocked, "no checkout"), destinations), Map.of());

        assertEquals(Set.of("p1", "p2"), staging.rootProjects());
    }

    @Test
    void aProjectHoldingOnlyPrerequisitesStillOffersASkip() {
        add("base", first, List.of());
        add("top", second, List.of(), "base");
        Map<TaskId, Destination> destinations = new LinkedHashMap<>();
        destinations.put(TaskId.of("base"), dest("p1"));
        destinations.put(TaskId.of("top"), dest("p2"));
        TaskMirrorDialog.Staging staging = new TaskMirrorDialog.Staging(
                batch(selected("top", "other"), Map.of(TaskId.of("other"), "gone"), destinations), Map.of());

        assertEquals(Set.of("p2"), staging.rootProjects());
    }
}
