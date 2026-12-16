package app.drydock.tasks;

import app.drydock.domain.PrState;
import app.drydock.domain.RepositoryId;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The merged-but-not-done classification (pure rules, no I/O): which tasks
 * still carry a non-terminal status although their work has already landed
 -- a merged pull request -- and which {@code dd/} worktrees and branches
 * nothing live needs any more.
 *
 * <p>EVIDENCE, THREE SOURCES, JOINED BY THE CALLER: the task store snapshot
 * (documents, statuses, session ids), the run receipts (task → session →
 * worktree provenance that survives catalog deletion, T27a) and one map of
 * merged pull requests keyed by head ref (the persisted {@code MERGED}
 * session states plus a {@code gh pr list --state merged} pass the caller
 * ran). The rules never query anything: every input is resolved data, so
 * the classification is deterministic and testable headless.</p>
 *
 * <p>MERGED MEANS MERGED: every worktree and branch this classification
 * reports is backed by merged evidence. A worktree whose branch has not
 * merged is active work (or the Session Done flow's business) and is never
 * listed here, whatever its task's status -- this view must never offer to
 * delete unlanded work.</p>
 */
public final class MergedTaskRules {

    /** One catalog session's merge-relevant state, resolved by the caller. */
    public record SessionState(PrState prState, Optional<Integer> prNumber, Optional<Path> worktree,
                               Optional<String> branch, boolean live) {

        public SessionState {
            Objects.requireNonNull(prState, "prState");
            prNumber = prNumber == null ? Optional.empty() : prNumber;
            worktree = worktree == null ? Optional.empty() : worktree;
            branch = branch == null ? Optional.empty() : branch;
        }
    }

    /** One worktree's path and checked-out branch, as the caller's listing reports it. */
    public record WorktreeRow(Path path, Optional<String> branch) {

        public WorktreeRow {
            Objects.requireNonNull(path, "path");
            branch = branch == null ? Optional.empty() : branch;
        }
    }

    /** One task whose work has merged while its status is not terminal. */
    public record MergedTask(TaskId task, RepositoryId repository, String title, TaskStatus status,
                             Optional<Integer> prNumber, Optional<Path> worktree, List<String> sessions) {

        public MergedTask {
            Objects.requireNonNull(task, "task");
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(status, "status");
            prNumber = prNumber == null ? Optional.empty() : prNumber;
            worktree = worktree == null ? Optional.empty() : worktree;
            sessions = List.copyOf(sessions);
        }
    }

    /** Why a worktree or branch is an orphan. */
    public enum OrphanReason {
        /** The {@code dd/} branch names no task the store knows. */
        NO_TASK,
        /** The branch's task is done or dropped -- the work landed, the task was closed, the checkout stayed. */
        TERMINAL_TASK
    }

    /** One orphan worktree a cleanup may remove (and may delete its branch). */
    public record OrphanWorktree(Path path, String branch, OrphanReason reason) {

        public OrphanWorktree {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(branch, "branch");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** One leftover {@code dd/} branch, merged, not checked out anywhere, its task absent or terminal. */
    public record OrphanBranch(String branch, int prNumber, OrphanReason reason) {

        public OrphanBranch {
            Objects.requireNonNull(branch, "branch");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** The classification's answer; both lists immutable and sorted. */
    public record Report(List<MergedTask> tasks, List<OrphanWorktree> worktrees, List<OrphanBranch> branches) {

        public Report {
            tasks = List.copyOf(tasks);
            worktrees = List.copyOf(worktrees);
            branches = List.copyOf(branches);
        }
    }

    private MergedTaskRules() {
    }

    /**
     * Classifies one join of the three evidence sources.
     *
     * @param tasks          every task document of the snapshot (all repositories, all statuses)
     * @param sessions       every catalog session by id (live and stopped; the caller decides liveness, T07)
     * @param receipts       run receipts (LAUNCH and PREPARE rows join a session to its task; FORGET releases)
     * @param mergedHeadRefs merged pull requests by head ref name ({@code dd/<task-id>} included;
     *                       {@code dd/} ids are globally unique (D4), so refs cannot collide across
     *                       repositories), mapped to the pull request's number when known
     * @param worktrees      the worktrees the caller listed, all repositories
     */
    public static Report classify(List<TaskDocument> tasks, Map<String, SessionState> sessions,
                                  List<TaskRun> receipts, Map<String, Integer> mergedHeadRefs,
                                  List<WorktreeRow> worktrees) {
        Objects.requireNonNull(tasks, "tasks");
        Objects.requireNonNull(sessions, "sessions");
        Objects.requireNonNull(receipts, "receipts");
        Objects.requireNonNull(mergedHeadRefs, "mergedHeadRefs");
        Objects.requireNonNull(worktrees, "worktrees");

        Map<TaskId, TaskDocument> byId = new LinkedHashMap<>();
        for (TaskDocument task : tasks) {
            byId.put(task.id(), task);
        }
        // Receipt rows that still serve their task: PREPARE and LAUNCH hold the
        // reservation; FORGET releases it (P4), FAILURE records a failed launch.
        Map<TaskId, List<TaskRun>> liveRows = new LinkedHashMap<>();
        for (TaskRun run : receipts) {
            if (run.phase() == TaskRun.Phase.LAUNCH || run.phase() == TaskRun.Phase.PREPARE) {
                liveRows.computeIfAbsent(run.task(), ignored -> new ArrayList<>()).add(run);
            }
        }

        List<MergedTask> mergedTasks = new ArrayList<>();
        for (TaskDocument task : byId.values()) {
            if (task.status() == TaskStatus.DONE || task.status() == TaskStatus.DROPPED) {
                continue;
            }
            Optional<Integer> prNumber = prNumberOf(task, sessions, liveRows.get(task.id()), mergedHeadRefs);
            if (prNumber.isEmpty()) {
                continue;
            }
            mergedTasks.add(new MergedTask(task.id(), task.repository(), task.title(), task.status(),
                    prNumber, worktreeOf(task, sessions, liveRows.get(task.id()), worktrees),
                    sessionIds(task, liveRows.get(task.id()))));
        }
        mergedTasks.sort(Comparator.comparing(task -> task.task().text()));

        List<OrphanWorktree> orphanWorktrees = new ArrayList<>();
        Set<String> worktreeBranches = new LinkedHashSet<>();
        for (WorktreeRow row : worktrees) {
            String branch = row.branch().orElse(null);
            if (branch == null) {
                continue;
            }
            worktreeBranches.add(branch);
            TaskId task = StackBranches.taskOf(branch);
            if (task == null) {
                continue;
            }
            if (!mergedHeadRefs.containsKey(branch)) {
                continue;
            }
            TaskDocument document = byId.get(task);
            if (document != null && document.status() != TaskStatus.DONE
                    && document.status() != TaskStatus.DROPPED) {
                continue;
            }
            orphanWorktrees.add(new OrphanWorktree(row.path(), branch,
                    document == null ? OrphanReason.NO_TASK : OrphanReason.TERMINAL_TASK));
        }
        orphanWorktrees.sort(Comparator.comparing(orphan -> orphan.path().toString()));

        List<OrphanBranch> orphanBranches = new ArrayList<>();
        for (Map.Entry<String, Integer> merged : mergedHeadRefs.entrySet()) {
            String branch = merged.getKey();
            if (worktreeBranches.contains(branch)) {
                continue;
            }
            TaskId task = StackBranches.taskOf(branch);
            if (task == null) {
                continue;
            }
            TaskDocument document = byId.get(task);
            if (document != null && document.status() != TaskStatus.DONE
                    && document.status() != TaskStatus.DROPPED) {
                continue;
            }
            orphanBranches.add(new OrphanBranch(branch, merged.getValue(),
                    document == null ? OrphanReason.NO_TASK : OrphanReason.TERMINAL_TASK));
        }
        orphanBranches.sort(Comparator.comparing(OrphanBranch::branch));

        return new Report(mergedTasks, orphanWorktrees, orphanBranches);
    }

    /**
     * The merged pull request's number for {@code task}: a joined session's
     * persisted {@code MERGED} number first, then the head-ref map (the
     * session's branch, else the task's {@code dd/} branch). Empty when
     * nothing about the task's work has merged.
     */
    private static Optional<Integer> prNumberOf(TaskDocument task, Map<String, SessionState> sessions,
                                                List<TaskRun> rows, Map<String, Integer> mergedHeadRefs) {
        for (String sessionId : sessionIds(task, rows)) {
            SessionState session = sessions.get(sessionId);
            if (session == null) {
                continue;
            }
            if (session.prState() == PrState.MERGED && session.prNumber().isPresent()) {
                return session.prNumber();
            }
            if (session.branch().isPresent() && mergedHeadRefs.containsKey(session.branch().get())) {
                return Optional.of(mergedHeadRefs.get(session.branch().get()));
            }
        }
        Integer direct = mergedHeadRefs.get(StackBranches.name(task.id()));
        return Optional.ofNullable(direct);
    }

    /**
     * The task's worktree: the worktree listed under the task's {@code dd/}
     * branch first (the freshest source), then the newest live receipt row's
     * worktree, then a merged session's own worktree root.
     */
    private static Optional<Path> worktreeOf(TaskDocument task, Map<String, SessionState> sessions,
                                             List<TaskRun> rows, List<WorktreeRow> worktrees) {
        String branch = StackBranches.name(task.id());
        for (WorktreeRow row : worktrees) {
            if (row.branch().map(branch::equals).orElse(false)) {
                return Optional.of(row.path());
            }
        }
        if (rows != null) {
            // Receipts are appended in order (T27a); the last LAUNCH row is the
            // newest launch this task has.
            for (int i = rows.size() - 1; i >= 0; i--) {
                TaskRun row = rows.get(i);
                if (row.phase() == TaskRun.Phase.LAUNCH) {
                    return Optional.of(row.worktree());
                }
            }
        }
        for (String sessionId : sessionIds(task, rows)) {
            SessionState session = sessions.get(sessionId);
            if (session != null) {
                return session.worktree();
            }
        }
        return Optional.empty();
    }

    /**
     * The session ids joined to the task: the document's own list (what the
     * launch persisted, D10) plus every live receipt row's session id --
     * provenance that survives catalog deletion still names the session a
     * task ran in.
     */
    private static List<String> sessionIds(TaskDocument task, List<TaskRun> rows) {
        Set<String> ids = new LinkedHashSet<>(task.sessions());
        if (rows != null) {
            for (TaskRun row : rows) {
                if (!row.session().isEmpty()) {
                    ids.add(row.session());
                }
            }
        }
        return new ArrayList<>(ids);
    }
}
