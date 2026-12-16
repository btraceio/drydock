package app.drydock.delayedtasks;

import app.drydock.domain.RepositoryId;
import app.drydock.git.WorktreeService;
import app.drydock.mcp.TaskToolContext;
import app.drydock.tasks.MergedTaskRules;
import app.drydock.tasks.TaskId;
import app.drydock.tasks.TaskSnapshot;
import app.drydock.tasks.TaskState;
import app.drydock.tasks.TaskStatus;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

/**
 * The merged-task cleanup engine: the plan the dialog offers (merged
 * not-done tasks and orphan {@code dd/} worktrees and branches of one
 * repository) and the execution of the user's selection -- mark done,
 * drop worktree, optionally delete the branch. The human's dialog confirm
 * is the HUMAN actor of every status write; the work is merged, so
 * removing the checkout and the branch cannot lose unlanded work, and the
 * not-clean guard still refuses a worktree with uncommitted files instead
 * of discarding them.
 *
 * <p>Every step runs on futures -- the service's store executor for the
 * status writes, the worktree service's executor for the removals -- so
 * nothing here blocks a UI thread, and the steps chain sequentially: one
 * item's failure is recorded as that item's outcome and never aborts the
 * rest.</p>
 */
public final class MergedTaskCleanup {

    /** One merged-not-done task the dialog offers to close. */
    public record Unit(TaskId task, String title, TaskStatus status, Optional<Integer> prNumber,
                       Optional<Path> worktree, Optional<String> branch, List<String> sessions) {

        public Unit {
            Objects.requireNonNull(task, "task");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(status, "status");
            prNumber = prNumber == null ? Optional.empty() : prNumber;
            worktree = worktree == null ? Optional.empty() : worktree;
            branch = branch == null ? Optional.empty() : branch;
            sessions = List.copyOf(sessions);
        }
    }

    /** One orphan worktree or worktree-less merged branch the dialog offers to drop. */
    public record OrphanUnit(Optional<Path> worktree, Optional<String> branch,
                             MergedTaskRules.OrphanReason reason, TaskId task) {

        public OrphanUnit {
            worktree = worktree == null ? Optional.empty() : worktree;
            branch = branch == null ? Optional.empty() : branch;
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(task, "task");
        }
    }

    /** What the dialog shows; both lists immutable. */
    public record Plan(List<Unit> units, List<OrphanUnit> orphans) {

        public Plan {
            units = List.copyOf(units);
            orphans = List.copyOf(orphans);
        }

        public boolean isEmpty() {
            return units.isEmpty() && orphans.isEmpty();
        }
    }

    /** One executed item's outcome: what it was, whether it committed, and the detail. */
    public record Step(String what, boolean committed, String detail) {

        public Step {
            Objects.requireNonNull(what, "what");
            detail = detail == null ? "" : detail;
        }
    }

    /** The worktree seam: per-repository listing and guarded removal. */
    public interface Worktrees {
        /** The repository's worktrees, as {@link WorktreeService#list} reports them. */
        CompletableFuture<List<WorktreeService.Worktree>> list(Path repositoryRoot);

        /**
         * Removes the worktree (and, when the branch is present, deletes it),
         * as {@link WorktreeService#remove} does: the not-clean guard refuses
         * with {@link app.drydock.git.WorktreeNotCleanException}.
         */
        CompletableFuture<Void> remove(Path repositoryRoot, Path worktree, Optional<String> branch);
    }

    private final DelayedTaskService tasks;
    private final Worktrees worktrees;
    /** Persists MERGED for a catalog session gh reports merged (session id text, PR number). */
    private final BiConsumer<String, Integer> persistMerged;

    public MergedTaskCleanup(DelayedTaskService tasks, Worktrees worktrees,
                             BiConsumer<String, Integer> persistMerged) {
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        this.worktrees = Objects.requireNonNull(worktrees, "worktrees");
        this.persistMerged = Objects.requireNonNull(persistMerged, "persistMerged");
    }

    /**
     * Gathers and classifies one repository's cleanup plan: the merged
     * not-done tasks filed under {@code repository}, and the orphan
     * {@code dd/} worktrees and branches of {@code repositoryRoot}. As a
     * side effect, every catalog session whose branch the merged listing
     * carries but whose persisted state does not say MERGED yet gets the
     * persisted state recorded, so every later reader of the catalog sees
     * the merge.
     */
    public CompletableFuture<Plan> plan(RepositoryId repository, Path repositoryRoot) {
        Objects.requireNonNull(repository, "repository");
        Objects.requireNonNull(repositoryRoot, "repositoryRoot");
        return tasks.cleanupEvidence().thenCombine(tasks.snapshot(), (evidence, snapshot) -> {
            persistDiscoveredMerges(evidence);
            return classify(repository, repositoryRoot, evidence, snapshot);
        });
    }

    /** Records MERGED for sessions whose branch is merged but whose state is not persisted as merged yet. */
    private void persistDiscoveredMerges(TaskToolContext.CleanupEvidence evidence) {
        for (Map.Entry<String, Integer> merged : evidence.mergedHeadRefs().entrySet()) {
            for (Map.Entry<String, MergedTaskRules.SessionState> entry : evidence.sessions().entrySet()) {
                MergedTaskRules.SessionState session = entry.getValue();
                if (session.branch().isPresent() && session.branch().get().equals(merged.getKey())
                        && session.prState() != app.drydock.domain.PrState.MERGED) {
                    persistMerged.accept(entry.getKey(), merged.getValue());
                }
            }
        }
    }

    private Plan classify(RepositoryId repository, Path repositoryRoot,
                          TaskToolContext.CleanupEvidence evidence, TaskSnapshot snapshot) {
        // This repository's worktrees, listed fresh: the evidence's rows span
        // every repository and carry no repository tag, and orphans must be
        // scoped to the repository the dialog is cleaning.
        List<MergedTaskRules.WorktreeRow> repoRows = new ArrayList<>();
        for (WorktreeService.Worktree worktree : join(worktrees.list(repositoryRoot))) {
            repoRows.add(new MergedTaskRules.WorktreeRow(
                    worktree.path().toAbsolutePath().normalize(), worktree.branch()));
        }
        MergedTaskRules.Report report = MergedTaskRules.classify(snapshot.documents(),
                evidence.sessions(), evidence.receipts(), evidence.mergedHeadRefs(), repoRows);
        List<Unit> units = new ArrayList<>();
        for (MergedTaskRules.MergedTask task : report.tasks()) {
            if (!task.repository().equals(repository)) {
                continue;
            }
            Optional<String> branch = task.worktree().isPresent()
                    ? Optional.of(app.drydock.tasks.StackBranches.name(task.task()))
                    : Optional.empty();
            units.add(new Unit(task.task(), task.title(), task.status(), task.prNumber(),
                    task.worktree(), branch, task.sessions()));
        }
        List<OrphanUnit> orphans = new ArrayList<>();
        for (MergedTaskRules.OrphanWorktree orphan : report.worktrees()) {
            orphans.add(new OrphanUnit(Optional.of(orphan.path()), Optional.of(orphan.branch()),
                    orphan.reason(), app.drydock.tasks.StackBranches.taskOf(orphan.branch())));
        }
        for (MergedTaskRules.OrphanBranch branch : report.branches()) {
            orphans.add(new OrphanUnit(Optional.empty(), Optional.of(branch.branch()),
                    branch.reason(), app.drydock.tasks.StackBranches.taskOf(branch.branch())));
        }
        return new Plan(units, orphans);
    }

    /**
     * Executes the dialog's selection: every selected unit is marked done
     * under the HUMAN actor (the dialog's confirm is that human act) and,
     * when asked, loses its worktree and {@code dd/} branch; every selected
     * orphan loses its worktree and branch. A refused status write keeps
     * the rest of that unit untouched and is reported; a not-clean worktree
     * is kept and reported, never forced.
     */
    public CompletableFuture<List<Step>> close(Path repositoryRoot, List<Unit> units,
                                               List<OrphanUnit> orphans, boolean removeWorktrees,
                                               boolean deleteBranches) {
        Objects.requireNonNull(repositoryRoot, "repositoryRoot");
        List<Step> steps = new ArrayList<>();
        CompletableFuture<List<Step>> chain = CompletableFuture.completedFuture(steps);
        for (Unit unit : List.copyOf(units)) {
            chain = chain.thenCompose(ignored -> closeUnit(repositoryRoot, unit, removeWorktrees, deleteBranches)
                    .thenApply(added -> {
                        steps.addAll(added);
                        return steps;
                    }));
        }
        for (OrphanUnit orphan : List.copyOf(orphans)) {
            chain = chain.thenCompose(ignored -> dropOrphan(repositoryRoot, orphan, removeWorktrees, deleteBranches)
                    .thenApply(added -> {
                        steps.addAll(added);
                        return steps;
                    }));
        }
        return chain;
    }

    private CompletableFuture<List<Step>> closeUnit(Path repositoryRoot, Unit unit,
                                                    boolean removeWorktrees, boolean deleteBranches) {
        String what = "'" + unit.title() + "' (" + unit.task().text() + ")";
        return tasks.updateStatus(unit.task(), TaskState.Actor.HUMAN, TaskStatus.DONE)
                .thenCompose(outcome -> {
                    List<Step> steps = new ArrayList<>();
                    if (outcome.refused()) {
                        steps.add(new Step(what, false,
                                "the task store refused the close: " + outcome.refusal()));
                        return CompletableFuture.completedFuture(steps);
                    }
                    steps.add(new Step(what, true, "marked done"));
                    if (!removeWorktrees || unit.worktree().isEmpty()) {
                        return CompletableFuture.completedFuture(steps);
                    }
                    return dropWorktree(what, repositoryRoot, unit.worktree().get(),
                            deleteBranches ? unit.branch() : Optional.empty())
                            .thenApply(drop -> {
                                steps.add(drop);
                                return steps;
                            });
                });
    }

    private CompletableFuture<List<Step>> dropOrphan(Path repositoryRoot, OrphanUnit orphan,
                                                     boolean removeWorktrees, boolean deleteBranches) {
        if (!removeWorktrees || orphan.worktree().isEmpty()) {
            return CompletableFuture.completedFuture(List.of(new Step(
                    orphan.worktree().isPresent() ? orphan.worktree().get().toString()
                            : orphan.branch().orElse("?"),
                    false, "nothing to do without the worktree choice")));
        }
        return dropWorktree("worktree " + orphan.worktree().get(), repositoryRoot, orphan.worktree().get(),
                deleteBranches ? orphan.branch() : Optional.empty())
                .thenApply(List::of);
    }

    private CompletableFuture<Step> dropWorktree(String what, Path repositoryRoot, Path worktree,
                                                 Optional<String> branch) {
        return worktrees.remove(repositoryRoot, worktree, branch)
                .<Step>thenApply(ignored -> new Step(what, true, branch.isPresent()
                        ? "worktree and branch " + branch.get() + " removed"
                        : "worktree removed"))
                .exceptionally(failure -> {
                    Throwable cause = failure instanceof java.util.concurrent.CompletionException c
                            && c.getCause() != null ? c.getCause() : failure;
                    if (cause instanceof app.drydock.git.WorktreeNotCleanException) {
                        return new Step(what, false, "kept: the worktree has uncommitted or"
                                + " untracked files; clean it up by hand");
                    }
                    return new Step(what, false, "kept: " + cause.getMessage());
                });
    }

    private static <T> T join(CompletableFuture<T> future) {
        return future.join();
    }
}
