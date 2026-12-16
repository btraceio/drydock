package app.drydock.delayedtasks;

import app.drydock.domain.RepositoryId;
import app.drydock.git.WorktreeNotCleanException;
import app.drydock.git.WorktreeService;
import app.drydock.tasks.TaskId;
import app.drydock.tasks.TaskStatus;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The cleanup execution: a selected merged task is marked done under the
 * HUMAN actor and its worktree and branch removed through the seam; a
 * refused close keeps the worktree; a not-clean worktree is kept and
 * named, never forced; an orphan drops without any status write. */
class MergedTaskCleanupTest {

    private static final long LIMIT_MILLIS = 20_000;

    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    /** The removals the fake seam was asked for; optionally refuses not-clean. */
    private static final class FakeWorktrees implements MergedTaskCleanup.Worktrees {
        record Removal(Path root, Path worktree, Optional<String> branch) { }
        final List<Removal> removals = new java.util.ArrayList<>();
        final List<Path> listings = new java.util.ArrayList<>();
        boolean notClean;

        @Override
        public CompletableFuture<List<WorktreeService.Worktree>> list(Path repositoryRoot) {
            listings.add(repositoryRoot);
            return CompletableFuture.completedFuture(List.of());
        }

        @Override
        public CompletableFuture<Void> remove(Path repositoryRoot, Path worktree, Optional<String> branch) {
            if (notClean) {
                return CompletableFuture.failedFuture(new WorktreeNotCleanException(worktree));
            }
            removals.add(new Removal(repositoryRoot, worktree, branch));
            return CompletableFuture.completedFuture(null);
        }
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(LIMIT_MILLIS, TimeUnit.MILLISECONDS);
    }

    private static MergedTaskCleanup.Unit unit(TaskId id, String title) {
        return new MergedTaskCleanup.Unit(id, title, TaskStatus.OPEN, Optional.of(5),
                Optional.of(Path.of("/wt/" + id.text())), Optional.of("dd/" + id.text()), List.of());
    }

    @Test
    void closeMarksDoneAndDropsTheWorktreeAndBranch(@TempDir Path root) throws Exception {
        RepositoryId repository = RepositoryId.newId();
        FakeWorktrees worktrees = new FakeWorktrees();
        try (DelayedTaskService service = new DelayedTaskService(root, executor, List::of, List::of)) {
            await(service.initialize());
            TaskId id = await(service.create("Landed work", List.of(), repository)).document().id();
            MergedTaskCleanup cleanup = new MergedTaskCleanup(service, worktrees, (ignored, number) -> { });
            List<MergedTaskCleanup.Step> steps = await(cleanup.close(root,
                    List.of(unit(id, "Landed work")), List.of(), true, true));
            assertEquals(2, steps.size(), "one step for the close, one for the drop: " + steps);
            assertTrue(steps.get(0).committed(), steps.get(0).detail());
            assertTrue(steps.get(1).committed(), steps.get(1).detail());
            assertEquals(TaskStatus.DONE, await(service.snapshot()).byId().get(id).status());
            assertEquals(1, worktrees.removals.size());
            assertEquals(Optional.of("dd/" + id.text()), worktrees.removals.get(0).branch());
        }
    }

    @Test
    void aRefusedCloseKeepsTheWorktreeAndIsReported(@TempDir Path root) throws Exception {
        FakeWorktrees worktrees = new FakeWorktrees();
        try (DelayedTaskService service = new DelayedTaskService(root, executor, List::of, List::of)) {
            await(service.initialize());
            MergedTaskCleanup cleanup = new MergedTaskCleanup(service, worktrees, (ignored, number) -> { });
            TaskId missing = TaskId.of("no-such-task-0001");
            List<MergedTaskCleanup.Step> steps = await(cleanup.close(root,
                    List.of(unit(missing, "Ghost work")), List.of(), true, true));
            assertFalse(steps.get(0).committed());
            assertTrue(steps.get(0).detail().contains("refused"), steps.get(0).detail());
            assertTrue(worktrees.removals.isEmpty(), "a refused close never removes the worktree");
        }
    }

    @Test
    void aNotCleanWorktreeIsKeptAndNamedNeverForced(@TempDir Path root) throws Exception {
        RepositoryId repository = RepositoryId.newId();
        FakeWorktrees worktrees = new FakeWorktrees();
        worktrees.notClean = true;
        try (DelayedTaskService service = new DelayedTaskService(root, executor, List::of, List::of)) {
            await(service.initialize());
            TaskId id = await(service.create("Landed but dirty", List.of(), repository)).document().id();
            MergedTaskCleanup cleanup = new MergedTaskCleanup(service, worktrees, (ignored, number) -> { });
            List<MergedTaskCleanup.Step> steps = await(cleanup.close(root,
                    List.of(unit(id, "Landed but dirty")), List.of(), true, true));
            assertEquals(2, steps.size(), "the close and the kept drop are both reported: " + steps);
            assertTrue(steps.get(0).committed(), "the close itself committed");
            assertFalse(steps.get(1).committed());
            assertTrue(steps.get(1).detail().contains("uncommitted"), steps.get(1).detail());
            assertTrue(worktrees.removals.isEmpty(), "a not-clean worktree is never forced");
            assertEquals(TaskStatus.DONE, await(service.snapshot()).byId().get(id).status());
        }
    }

    @Test
    void anOrphanDropsWithoutAnyStatusWrite(@TempDir Path root) throws Exception {
        FakeWorktrees worktrees = new FakeWorktrees();
        try (DelayedTaskService service = new DelayedTaskService(root, executor, List::of, List::of)) {
            await(service.initialize());
            MergedTaskCleanup cleanup = new MergedTaskCleanup(service, worktrees, (ignored, number) -> { });
            MergedTaskCleanup.OrphanUnit orphan = new MergedTaskCleanup.OrphanUnit(
                    Optional.of(Path.of("/wt/orphan")), Optional.of("dd/orphan-x1y2"),
                    app.drydock.tasks.MergedTaskRules.OrphanReason.NO_TASK, TaskId.of("orphan-x1y2"));
            List<MergedTaskCleanup.Step> steps = await(cleanup.close(root,
                    List.of(), List.of(orphan), true, true));
            assertTrue(steps.get(0).committed(), steps.get(0).detail());
            assertEquals(1, worktrees.removals.size());
            assertEquals(Optional.of("dd/orphan-x1y2"), worktrees.removals.get(0).branch());
            assertTrue(await(service.snapshot()).documents().isEmpty(), "no task was touched");
        }
    }

    @Test
    void withoutTheWorktreeChoiceNothingIsRemoved(@TempDir Path root) throws Exception {
        RepositoryId repository = RepositoryId.newId();
        FakeWorktrees worktrees = new FakeWorktrees();
        try (DelayedTaskService service = new DelayedTaskService(root, executor, List::of, List::of)) {
            await(service.initialize());
            TaskId id = await(service.create("Close only", List.of(), repository)).document().id();
            MergedTaskCleanup cleanup = new MergedTaskCleanup(service, worktrees, (ignored, number) -> { });
            List<MergedTaskCleanup.Step> steps = await(cleanup.close(root,
                    List.of(unit(id, "Close only")), List.of(), false, true));
            assertTrue(steps.get(0).committed());
            assertEquals("marked done", steps.get(0).detail());
            assertTrue(worktrees.removals.isEmpty());
            assertEquals(TaskStatus.DONE, await(service.snapshot()).byId().get(id).status());
        }
    }
}
