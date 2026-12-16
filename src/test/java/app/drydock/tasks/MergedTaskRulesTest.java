package app.drydock.tasks;

import app.drydock.domain.PrState;
import app.drydock.domain.RepositoryId;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The merged-but-not-done classification: a task is listed exactly when
 * its work has merged (persisted MERGED, its session's branch, or its own
 * {@code dd/} branch) while its status is open, started or review; a
 * {@code dd/} worktree or branch is an orphan exactly when its branch has
 * merged and its task is absent or terminal. Nothing unmerged is ever
 * reported. */
class MergedTaskRulesTest {

    private static final RepositoryId REPO = RepositoryId.of("00000000-0000-0000-0000-000000000001");

    private static TaskDocument task(String id, TaskStatus status, String... sessions) {
        return new TaskDocument(TaskId.of(id), REPO, "Task " + id, status, DoneBy.HUMAN,
                Optional.empty(), List.of(), List.of(sessions), List.of(), Optional.empty(),
                Optional.empty(), "", "body");
    }

    private static MergedTaskRules.SessionState session(PrState prState, String branch, String worktree,
                                                        boolean live) {
        return new MergedTaskRules.SessionState(prState, prState == PrState.MERGED ? Optional.of(7) : Optional.empty(),
                worktree == null ? Optional.empty() : Optional.of(Path.of(worktree)),
                branch == null ? Optional.empty() : Optional.of(branch), live);
    }

    private static TaskRun launch(String task, String session, String worktree) {
        return new TaskRun(TaskId.of(task), TaskRun.Phase.LAUNCH, Instant.EPOCH, session, Path.of(worktree),
                Path.of("/owner/catalog"), List.of(), "note");
    }

    @Test
    void mergedByPersistedSessionState() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.OPEN, "s1")),
                Map.of("s1", session(PrState.MERGED, null, "/wt/one", false)),
                List.of(), Map.of(), List.of());
        assertEquals(1, report.tasks().size());
        assertEquals(Optional.of(7), report.tasks().get(0).prNumber());
        assertTrue(report.worktrees().isEmpty());
        assertTrue(report.branches().isEmpty());
    }

    @Test
    void mergedBySessionBranchInTheMergedListing() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.REVIEW, "s1")),
                Map.of("s1", session(PrState.OPEN, "fix-a1b2", null, true)),
                List.of(), Map.of("fix-a1b2", 42), List.of());
        assertEquals(1, report.tasks().size());
        assertEquals(Optional.of(42), report.tasks().get(0).prNumber());
    }

    @Test
    void mergedByTheTaskStackedBranchAlone() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.STARTED)),
                Map.of(), List.of(), Map.of("dd/fix-a1b2", 9), List.of());
        assertEquals(1, report.tasks().size());
    }

    @Test
    void receiptJoinsASessionTheDocumentDoesNotList() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.OPEN)),
                Map.of("s9", session(PrState.MERGED, null, null, false)),
                List.of(launch("fix-a1b2", "s9", "/wt/nine")),
                Map.of(), List.of());
        assertEquals(1, report.tasks().size());
        assertEquals(Optional.of(Path.of("/wt/nine")), report.tasks().get(0).worktree());
        assertEquals(List.of("s9"), report.tasks().get(0).sessions());
    }

    @Test
    void aForgottenReceiptReleasesTheSession() {
        TaskRun forgotten = new TaskRun(TaskId.of("fix-a1b2"), TaskRun.Phase.FORGET, Instant.EPOCH, "s9",
                Path.of("/wt/nine"), Path.of("/owner/catalog"), List.of(), "note");
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.OPEN)),
                Map.of("s9", session(PrState.MERGED, null, null, false)),
                List.of(forgotten), Map.of(), List.of());
        assertTrue(report.tasks().isEmpty());
    }

    @Test
    void unmergedWorkIsNeverListed() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.STARTED, "s1")),
                Map.of("s1", session(PrState.OPEN, "fix-a1b2", "/wt/one", true)),
                List.of(), Map.of("dd/other-b2c3", 5), List.of());
        assertTrue(report.tasks().isEmpty());
    }

    @Test
    void terminalTasksAreNotListed() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.DONE, "s1"), task("fix-c3d4", TaskStatus.DROPPED)),
                Map.of("s1", session(PrState.MERGED, null, null, false)),
                List.of(), Map.of("dd/fix-c3d4", 3), List.of());
        assertTrue(report.tasks().isEmpty());
    }

    @Test
    void worktreeOfAMergedTaskPrefersTheDdBranchListing() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.OPEN, "s1")),
                Map.of("s1", session(PrState.MERGED, null, "/wt/old", false)),
                List.of(launch("fix-a1b2", "s1", "/wt/receipt")),
                Map.of(),
                List.of(new MergedTaskRules.WorktreeRow(Path.of("/wt/fresh"), Optional.of("dd/fix-a1b2"))));
        // The worktree listing is the freshest source: it wins over the
        // receipt and the session's recorded root.
        assertEquals(1, report.tasks().size());
        assertEquals(Optional.of(Path.of("/wt/fresh")), report.tasks().get(0).worktree());
    }

    @Test
    void mergedDdWorktreeOfAnAbsentTaskIsAnOrphan() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(), Map.of(), List.of(), Map.of("dd/fix-a1b2", 9),
                List.of(new MergedTaskRules.WorktreeRow(Path.of("/wt/one"), Optional.of("dd/fix-a1b2"))));
        assertEquals(1, report.worktrees().size());
        assertEquals(MergedTaskRules.OrphanReason.NO_TASK, report.worktrees().get(0).reason());
        assertTrue(report.branches().isEmpty(), "a checked-out branch is not a second orphan entry");
    }

    @Test
    void mergedDdWorktreeOfATerminalTaskIsAnOrphan() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.DONE)),
                Map.of(), List.of(), Map.of("dd/fix-a1b2", 9),
                List.of(new MergedTaskRules.WorktreeRow(Path.of("/wt/one"), Optional.of("dd/fix-a1b2"))));
        assertEquals(1, report.worktrees().size());
        assertEquals(MergedTaskRules.OrphanReason.TERMINAL_TASK, report.worktrees().get(0).reason());
    }

    @Test
    void anUnmergedDdWorktreeIsNeverAnOrphan() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.DONE)),
                Map.of(), List.of(), Map.of(),
                List.of(new MergedTaskRules.WorktreeRow(Path.of("/wt/one"), Optional.of("dd/fix-a1b2"))));
        assertTrue(report.worktrees().isEmpty());
    }

    @Test
    void aLiveTasksDdWorktreeIsNotAnOrphan() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.STARTED, "s1")),
                Map.of("s1", session(PrState.OPEN, null, "/wt/one", true)),
                List.of(), Map.of("dd/other-b2c3", 5),
                List.of(new MergedTaskRules.WorktreeRow(Path.of("/wt/one"), Optional.of("dd/fix-a1b2"))));
        assertTrue(report.worktrees().isEmpty());
        assertTrue(report.tasks().isEmpty());
    }

    @Test
    void aMergedDdBranchWithoutAWorktreeIsABranchOrphan() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.DONE)),
                Map.of(), List.of(), Map.of("dd/fix-a1b2", 9), List.of());
        assertEquals(1, report.branches().size());
        assertEquals(9, report.branches().get(0).prNumber());
    }

    @Test
    void branchOrphansNeedMergedEvidenceAndAStackedName() {
        MergedTaskRules.Report report = MergedTaskRules.classify(
                List.of(task("fix-a1b2", TaskStatus.OPEN, "s1")),
                Map.of("s1", session(PrState.OPEN, null, "/wt/one", true)),
                List.of(),
                Map.of("dd/fix-a1b2", 9, "feature/x", 1),
                List.of(new MergedTaskRules.WorktreeRow(Path.of("/wt/one"), Optional.of("dd/fix-a1b2"))));
        assertTrue(report.branches().isEmpty(), "a live task's branch and non-dd branches are never orphans");
    }
}
