package app.drydock.domain;

import app.drydock.agent.api.AgentKind;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * A session managed by this application (plan section 10.2).
 *
 * <p>Four distinct identifiers can be in play for a single running agent
 * process, and the plan is explicit that they must never be conflated:</p>
 *
 * <ul>
 *   <li>{@link #id()} -- the application-assigned {@link ManagedSessionId},
 *       stable for the lifetime of this metadata entry regardless of
 *       whether the agent CLI has ever actually run for it;</li>
 *   <li>{@link #agentSessionId()} -- the session ID the CLI itself
 *       assigns/reports, used with {@code --resume <id>};</li>
 *   <li>{@link #agentSessionName()} -- an explicit name assigned via
 *       {@code -n <name>}, used with {@code --resume <name>} when no session
 *       ID is known yet;</li>
 *   <li>the OS process ID of a currently-running agent process --
 *       deliberately not modeled here at all: it is transient runtime state
 *       owned by whatever process-supervision component launches the
 *       terminal, not persisted session metadata.</li>
 * </ul>
 *
 * <h2>Why the components are grouped</h2>
 *
 * <p>This record reached sixteen flat components, each with a {@code with*}
 * method that restated every one of them -- so adding a component meant a dozen
 * near-identical edits, and a missed one was caught by the compiler rather than
 * prevented by design. Three groups now carry invariants that used to live only
 * in prose:</p>
 *
 * <ul>
 *   <li>{@link PrLink} -- a PR number may only exist alongside {@code OPEN} or
 *       {@code MERGED}. The paired {@code withPr} existed precisely because
 *       these changed together; now the illegal pairing cannot be built.</li>
 *   <li>{@link AgentBinding} -- which CLI runs this session and what that CLI
 *       calls it. An id from one tool's store means nothing to another.</li>
 *   <li>{@link SessionWorkspace} -- the paths, plus whether drydock created the
 *       branch there, which the delete paths already read together.</li>
 * </ul>
 *
 * <p>The flat leaf accessors ({@link #prState()}, {@link #workingDirectory()}
 * and friends) are kept as delegates: over a hundred call sites read them, and
 * making every reader spell out the group would be churn for no invariant
 * gained. Grouping is for <em>construction and mutation</em>, which is where
 * the illegal states and the duplication actually were.</p>
 *
 * <p>Mutation goes through {@link #toBuilder()}. The {@code with*} methods stay
 * as one-line delegates because {@code withStatus} alone has more than forty
 * call sites, and rewriting those would be noise.</p>
 *
 * <p>{@link #forkedFrom()} names the session this one was forked from when the
 * work was handed to a different agent, and is empty for every session a human
 * started directly. It is never mutated after creation: that is the whole
 * lineage model, so chain depth ("the third harness on this work") is derived
 * by walking links rather than stored.</p>
 *
 * <p>{@link #namePinned()} records that a human explicitly confirmed a rename
 * of this session. The {@code session_rename} MCP tool refuses once it is set:
 * a name the human typed is theirs. Set only by an explicit confirm (Enter in
 * the inline editor, OK in the Rename dialog) -- never by a focus-loss commit,
 * which an agent can provoke by opening a tab.</p>
 *
 * <p>{@link #evalMode()} records that this session runs on the "eval" account:
 * the launched agent CLI is made to send an {@code x-target-account: eval}
 * request header so plugin/extension testing traffic is not charged against
 * ordinary usage. Set at creation by the human (a checkbox in the Start-session
 * modal), persisted, honored on resume, and inherited by a fork. Agent-driven
 * ({@code session_start}) sessions are never eval. Injection is implemented for Pi
 * (bridge extension); for Claude it is deferred (see the provider's own docs for
 * why no non-invasive path exists) and for Codex it is unsupported (built-in
 * provider cannot carry extra headers), so an eval session of those kinds is
 * marked and badged but its requests are not rerouted.</p>
 *
 * <p>{@link #flagged()} records that the human flagged this session for
 * follow-up: it needs their attention later, whatever its agent is doing. Only
 * the human sets or clears it (the task tree's Flag for Follow-up toggle);
 * nothing clears it on its own.</p>
 *
 * <p>{@link #purpose()} records why this managed row exists. Every row a
 * human created through the ordinary flows is {@link SessionPurpose#ORDINARY};
 * {@link SessionPurpose#EDITOR_QA} marks the one dedicated read-only
 * question-and-answer session a canonical Git checkout owns. The marker plus
 * the row's canonical working directory is the durable directory→session
 * index: persisted, so a restart (or a second IDE window) resolves the same
 * row instead of minting another one for the same checkout. Rows persisted
 * before the marker existed decode as {@code ORDINARY} — that is what they
 * are. The marker names the row's <em>purpose</em>, never its identity: the
 * display name is chosen for humans and is not the key.</p>
 *
 * <p>{@link #reviewSession()} records that the session was launched by a
 * review flow, for the review alone: the task tree lists such sessions under
 * their own node, apart from the sessions a human is working in. Set once,
 * with the rest of the prepared metadata the launch persists. It is not a
 * {@link SessionPurpose}: a marked purpose changes how a row is launched,
 * bound and ended, and a review session is an ordinary session in all of
 * those. Rows persisted before the marker existed decode as {@code false},
 * so a review started by an older build stays among the ordinary sessions.</p>
 *
 * <p>{@link #workspaceBox()} names the Datadog workspace box this session
 * runs on, and is empty for every local session — a row is <em>remote</em>
 * iff the binding is present. The binding is the row's only remote truth, so
 * a remote row never carries a real local workspace: whatever workspace is
 * supplied at construction is replaced by the box's deterministic
 * placeholder root ({@code binding.sshRemote().placeholderRoot()}), an empty
 * worktree root, and {@code branchCreatedHere = false} — the box-side
 * worktree owns the branch, not this Mac. {@code withWorkingDirectory} and
 * friends therefore cannot smuggle a local path onto a remote row.</p>
 */
public record ManagedAgentSession(
        ManagedSessionId id,
        RepositoryId repositoryId,
        String displayName,
        AgentBinding binding,
        SessionWorkspace workspace,
        SessionStatus status,
        Instant createdAt,
        Instant lastOpenedAt,
        Optional<Integer> lastExitCode,
        PrLink pr,
        boolean namePinned,
        Optional<ManagedSessionId> forkedFrom,
        boolean evalMode,
        Optional<WorkflowId> workflowId,
        boolean startedWithTask,
        boolean flagged,
        Optional<WorkspaceBoxBinding> workspaceBox,
        Optional<PullRequestTarget> targetPullRequest,
        SessionPurpose purpose,
        boolean reviewSession
) {

    /**
     * Why this managed row exists. The persisted names are a wire contract
     * (like {@link SessionMode}'s): never rename an existing constant.
     */
    public enum SessionPurpose {

        /** A session a human created through the ordinary flows. The default: every
         * row persisted before the purpose marker existed is ordinary. */
        ORDINARY,

        /** The one dedicated editor question-and-answer session a canonical Git
         * checkout owns (read-only; its checkout, not its name, identifies it). */
        EDITOR_QA;

        /** The persisted name — a wire contract; never rename an existing constant. */
        public String persistedName() {
            return name();
        }

        /**
         * The purpose persisted under {@code value}, or empty when the name is
         * not one this build knows. Callers decode leniently: an unrecognized
         * purpose must not cost the session row.
         */
        public static Optional<SessionPurpose> fromPersisted(String value) {
            for (SessionPurpose purpose : values()) {
                if (purpose.persistedName().equals(value)) {
                    return Optional.of(purpose);
                }
            }
            return Optional.empty();
        }
    }

    public ManagedAgentSession {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(repositoryId, "repositoryId");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(lastOpenedAt, "lastOpenedAt");
        Objects.requireNonNull(lastExitCode, "lastExitCode");
        Objects.requireNonNull(pr, "pr");
        Objects.requireNonNull(forkedFrom, "forkedFrom");
        Objects.requireNonNull(workflowId, "workflowId");
        Objects.requireNonNull(workspaceBox, "workspaceBox");
        Objects.requireNonNull(targetPullRequest, "targetPullRequest");

        if (displayName.isBlank()) {
            throw new IllegalArgumentException("ManagedAgentSession displayName must not be blank");
        }
        if (workspaceBox.isPresent()) {
            // A remote row's workspace is derived from its binding, never
            // stored alongside it: the placeholder root is unique per box,
            // worktrees live on the box, and the branch belongs to the
            // box-side worktree this Mac did not create.
            workspace = new SessionWorkspace(
                    workspaceBox.get().sshRemote().placeholderRoot(), Optional.empty(), false);
        }
    }

    /**
     * Older sessions have no explicit target; their branch PR remains discoverable.
     * Keep that separate from pr, which records the working branch's lifecycle.
     */
    public ManagedAgentSession(ManagedSessionId id, RepositoryId repositoryId, String displayName,
                               AgentBinding binding, SessionWorkspace workspace, SessionStatus status,
                               Instant createdAt, Instant lastOpenedAt, Optional<Integer> lastExitCode,
                               PrLink pr, boolean namePinned, Optional<ManagedSessionId> forkedFrom,
                               boolean evalMode, Optional<WorkflowId> workflowId, boolean startedWithTask,
                               boolean flagged, Optional<WorkspaceBoxBinding> workspaceBox) {
        this(id, repositoryId, displayName, binding, workspace, status, createdAt, lastOpenedAt, lastExitCode,
                pr, namePinned, forkedFrom, evalMode, workflowId, startedWithTask, flagged, workspaceBox,
                Optional.empty());
    }

    /**
     * As the canonical constructor with {@code reviewSession = false} — the
     * signature every construction site used before review sessions were
     * marked. A session built this way was not launched for a review.
     */
    public ManagedAgentSession(ManagedSessionId id, RepositoryId repositoryId, String displayName,
                               AgentBinding binding, SessionWorkspace workspace, SessionStatus status,
                               Instant createdAt, Instant lastOpenedAt, Optional<Integer> lastExitCode,
                               PrLink pr, boolean namePinned, Optional<ManagedSessionId> forkedFrom,
                               boolean evalMode, Optional<WorkflowId> workflowId, boolean startedWithTask,
                               boolean flagged, Optional<WorkspaceBoxBinding> workspaceBox,
                               Optional<PullRequestTarget> targetPullRequest, SessionPurpose purpose) {
        this(id, repositoryId, displayName, binding, workspace, status, createdAt, lastOpenedAt, lastExitCode,
                pr, namePinned, forkedFrom, evalMode, workflowId, startedWithTask, flagged, workspaceBox,
                targetPullRequest, purpose, false);
    }

    /**
     * As the canonical constructor with {@code purpose = ORDINARY} — the
     * signature every pre-purpose-marker construction site used. A session
     * built this way is an ordinary session by construction.
     */
    public ManagedAgentSession(ManagedSessionId id, RepositoryId repositoryId, String displayName,
                               AgentBinding binding, SessionWorkspace workspace, SessionStatus status,
                               Instant createdAt, Instant lastOpenedAt, Optional<Integer> lastExitCode,
                               PrLink pr, boolean namePinned, Optional<ManagedSessionId> forkedFrom,
                               boolean evalMode, Optional<WorkflowId> workflowId, boolean startedWithTask,
                               boolean flagged, Optional<WorkspaceBoxBinding> workspaceBox,
                               Optional<PullRequestTarget> targetPullRequest) {
        this(id, repositoryId, displayName, binding, workspace, status, createdAt, lastOpenedAt, lastExitCode,
                pr, namePinned, forkedFrom, evalMode, workflowId, startedWithTask, flagged, workspaceBox,
                targetPullRequest, SessionPurpose.ORDINARY);
    }

    /**
     * As the canonical constructor with {@code workspaceBox} empty — the
     * signature every pre-workspace-box construction site used. A session
     * built this way is local by construction.
     */
    public ManagedAgentSession(ManagedSessionId id, RepositoryId repositoryId, String displayName,
                               AgentBinding binding, SessionWorkspace workspace, SessionStatus status,
                               Instant createdAt, Instant lastOpenedAt, Optional<Integer> lastExitCode,
                               PrLink pr, boolean namePinned, Optional<ManagedSessionId> forkedFrom,
                               boolean evalMode, Optional<WorkflowId> workflowId, boolean startedWithTask,
                               boolean flagged) {
        this(id, repositoryId, displayName, binding, workspace, status, createdAt, lastOpenedAt, lastExitCode,
                pr, namePinned, forkedFrom, evalMode, workflowId, startedWithTask, flagged, Optional.empty());
    }

    /**
     * As the canonical constructor with {@code flagged = false} and {@code
     * workspaceBox} empty; for callers (and tests) that do not participate
     * in follow-up flagging or workspace boxes.
     */
    public ManagedAgentSession(ManagedSessionId id, RepositoryId repositoryId, String displayName,
                               AgentBinding binding, SessionWorkspace workspace, SessionStatus status,
                               Instant createdAt, Instant lastOpenedAt, Optional<Integer> lastExitCode,
                               PrLink pr, boolean namePinned, Optional<ManagedSessionId> forkedFrom,
                               boolean evalMode, Optional<WorkflowId> workflowId, boolean startedWithTask) {
        this(id, repositoryId, displayName, binding, workspace, status, createdAt, lastOpenedAt, lastExitCode,
                pr, namePinned, forkedFrom, evalMode, workflowId, startedWithTask, false);
    }

    /**
     * As the canonical constructor with {@code evalMode = false} and
     * {@code workflowId = Optional.empty()}; for callers (and tests) that
     * do not participate in eval mode or workflow grouping.
     */
    public ManagedAgentSession(ManagedSessionId id, RepositoryId repositoryId, String displayName,
                               AgentBinding binding, SessionWorkspace workspace, SessionStatus status,
                               Instant createdAt, Instant lastOpenedAt, Optional<Integer> lastExitCode,
                               PrLink pr, boolean namePinned, Optional<ManagedSessionId> forkedFrom) {
        this(id, repositoryId, displayName, binding, workspace, status, createdAt, lastOpenedAt, lastExitCode,
                pr, namePinned, forkedFrom, false, Optional.empty(), false);
    }

    /**
     * As the canonical constructor with {@code workflowId = Optional.empty()}
     * and {@code startedWithTask = false}; for callers (and tests) that do
     * not participate in workflow grouping or the resume prompt.
     */
    public ManagedAgentSession(ManagedSessionId id, RepositoryId repositoryId, String displayName,
                               AgentBinding binding, SessionWorkspace workspace, SessionStatus status,
                               Instant createdAt, Instant lastOpenedAt, Optional<Integer> lastExitCode,
                               PrLink pr, boolean namePinned, Optional<ManagedSessionId> forkedFrom,
                               boolean evalMode) {
        this(id, repositoryId, displayName, binding, workspace, status, createdAt, lastOpenedAt, lastExitCode,
                pr, namePinned, forkedFrom, evalMode, Optional.empty(), false);
    }

    // ---- leaf accessors, delegating into the groups --------------------------

    /** Whether this session runs on a workspace box; a row is remote iff this is present. */
    public Optional<WorkspaceBoxBinding> workspaceBox() {
        return workspaceBox;
    }

    public AgentKind agentKind() {
        return binding.kind();
    }

    public Optional<String> agentSessionId() {
        return binding.sessionId();
    }

    public Optional<String> agentSessionName() {
        return binding.sessionName();
    }

    /** Whether this session is read-only or has full access (see {@link SessionMode}). */
    public SessionMode mode() {
        return binding.mode();
    }

    /** Shorthand for the UI's read-only chip and the one-writer-per-worktree rule. */
    public boolean readOnly() {
        return binding.mode() == SessionMode.READ_ONLY;
    }

    public Path workingDirectory() {
        return workspace.workingDirectory();
    }

    public Optional<Path> worktreeRoot() {
        return workspace.worktreeRoot();
    }

    public boolean branchCreatedHere() {
        return workspace.branchCreatedHere();
    }

    /** Why this row exists; {@link SessionPurpose#EDITOR_QA} marks a checkout's Q&A session. */
    public boolean editorQa() {
        return purpose == SessionPurpose.EDITOR_QA;
    }

    public PrState prState() {
        return pr.state();
    }

    public Optional<Integer> prNumber() {
        return pr.number();
    }

    // ---- mutation -------------------------------------------------------------

    public Builder toBuilder() {
        return new Builder(this);
    }

    public ManagedAgentSession withDisplayName(String newDisplayName) {
        return toBuilder().displayName(newDisplayName).build();
    }

    public ManagedAgentSession withAgentKind(AgentKind newAgentKind) {
        return toBuilder().binding(binding.withKind(newAgentKind)).build();
    }

    public ManagedAgentSession withAgentSessionId(Optional<String> newAgentSessionId) {
        return toBuilder().binding(binding.withSessionId(newAgentSessionId)).build();
    }

    public ManagedAgentSession withAgentSessionName(Optional<String> newAgentSessionName) {
        return toBuilder().binding(binding.withSessionName(newAgentSessionName)).build();
    }

    public ManagedAgentSession withMode(SessionMode newMode) {
        return toBuilder().binding(binding.withMode(newMode)).build();
    }

    public ManagedAgentSession withWorkingDirectory(Path newWorkingDirectory) {
        return toBuilder().workspace(workspace.withWorkingDirectory(newWorkingDirectory)).build();
    }

    public ManagedAgentSession withWorktreeRoot(Optional<Path> newWorktreeRoot) {
        return toBuilder().workspace(workspace.withWorktreeRoot(newWorktreeRoot)).build();
    }

    public ManagedAgentSession withStatus(SessionStatus newStatus) {
        return toBuilder().status(newStatus).build();
    }

    public ManagedAgentSession withLastOpenedAt(Instant newLastOpenedAt) {
        return toBuilder().lastOpenedAt(newLastOpenedAt).build();
    }

    public ManagedAgentSession withLastExitCode(Optional<Integer> newLastExitCode) {
        return toBuilder().lastExitCode(newLastExitCode).build();
    }

    /** PR state and number always change together, which {@link PrLink} now enforces. */
    public ManagedAgentSession withPr(PrState newPrState, Optional<Integer> newPrNumber) {
        return toBuilder().pr(PrLink.of(newPrState, newPrNumber)).build();
    }

    public ManagedAgentSession withNamePinned(boolean newNamePinned) {
        return toBuilder().namePinned(newNamePinned).build();
    }

    /** Set once, when a fork is created; never cleared. */
    public ManagedAgentSession withForkedFrom(Optional<ManagedSessionId> newForkedFrom) {
        return toBuilder().forkedFrom(newForkedFrom).build();
    }

    public ManagedAgentSession withEvalMode(boolean newEvalMode) {
        return toBuilder().evalMode(newEvalMode).build();
    }

    /**
     * Sets which workflow this session belongs to. Not set-once: a session can
     * be moved between workflows or unaffiliated. Moving it does not move its
     * per-session brief -- that stays with the session.
     */
    public ManagedAgentSession withWorkflowId(Optional<WorkflowId> newWorkflowId) {
        return toBuilder().workflowId(newWorkflowId).build();
    }

    /**
     * Records whether the harness received a prompt at launch (the New Agent
     * Session dialog's task, a takeover brief). Only such a session carries
     * the fixed resume prompt on its next resume: a harness that never
     * received a task has nothing to continue.
     */
    public ManagedAgentSession withStartedWithTask(boolean newStartedWithTask) {
        return toBuilder().startedWithTask(newStartedWithTask).build();
    }

    /** Sets or clears the human's follow-up flag. */
    public ManagedAgentSession withFlagged(boolean newFlagged) {
        return toBuilder().flagged(newFlagged).build();
    }

    /** Set once, when a review flow prepares the row; see {@link #reviewSession()}. */
    public ManagedAgentSession withReviewSession(boolean newReviewSession) {
        return toBuilder().reviewSession(newReviewSession).build();
    }

    /** Set once, when the row is created; a Q&A row never becomes an ordinary one in place. */
    public ManagedAgentSession withPurpose(SessionPurpose newPurpose) {
        return toBuilder().purpose(newPurpose).build();
    }

    /**
     * The single construction path. Adding a component touches this class in
     * one place instead of once per {@code with*} method, which is the whole
     * reason it exists.
     */
    public static final class Builder {

        private ManagedSessionId id;
        private RepositoryId repositoryId;
        private String displayName;
        private AgentBinding binding;
        private SessionWorkspace workspace;
        private SessionStatus status;
        private Instant createdAt;
        private Instant lastOpenedAt;
        private Optional<Integer> lastExitCode;
        private PrLink pr;
        private boolean namePinned;
        private Optional<ManagedSessionId> forkedFrom;
        private boolean evalMode;
        private Optional<WorkflowId> workflowId;
        private boolean startedWithTask;
        private boolean flagged;
        private Optional<WorkspaceBoxBinding> workspaceBox;
        private Optional<PullRequestTarget> targetPullRequest;
        private SessionPurpose purpose;
        private boolean reviewSession;

        private Builder(ManagedAgentSession from) {
            this.id = from.id;
            this.repositoryId = from.repositoryId;
            this.displayName = from.displayName;
            this.binding = from.binding;
            this.workspace = from.workspace;
            this.status = from.status;
            this.createdAt = from.createdAt;
            this.lastOpenedAt = from.lastOpenedAt;
            this.lastExitCode = from.lastExitCode;
            this.pr = from.pr;
            this.namePinned = from.namePinned;
            this.forkedFrom = from.forkedFrom;
            this.evalMode = from.evalMode;
            this.workflowId = from.workflowId;
            this.startedWithTask = from.startedWithTask;
            this.flagged = from.flagged;
            this.workspaceBox = from.workspaceBox;
            this.targetPullRequest = from.targetPullRequest;
            this.purpose = from.purpose;
            this.reviewSession = from.reviewSession;
        }

        /**
         * A brand-new session: everything one cannot exist without, with the
         * rest at the values a session that has never run holds. Nothing is
         * defaulted that would be a lie -- {@code now} is the caller's clock,
         * not this class's.
         */
        public Builder(ManagedSessionId id, RepositoryId repositoryId, String displayName,
                       AgentBinding binding, SessionWorkspace workspace, Instant now) {
            this.id = id;
            this.repositoryId = repositoryId;
            this.displayName = displayName;
            this.binding = binding;
            this.workspace = workspace;
            this.status = SessionStatus.INACTIVE;
            this.createdAt = now;
            this.lastOpenedAt = now;
            this.lastExitCode = Optional.empty();
            this.pr = PrLink.none();
            this.namePinned = false;
            this.forkedFrom = Optional.empty();
            this.evalMode = false;
            this.workflowId = Optional.empty();
            this.startedWithTask = false;
            this.flagged = false;
            this.workspaceBox = Optional.empty();
            this.targetPullRequest = Optional.empty();
            this.purpose = SessionPurpose.ORDINARY;
            this.reviewSession = false;
        }

        public Builder id(ManagedSessionId value) {
            this.id = value;
            return this;
        }

        public Builder repositoryId(RepositoryId value) {
            this.repositoryId = value;
            return this;
        }

        public Builder displayName(String value) {
            this.displayName = value;
            return this;
        }

        public Builder binding(AgentBinding value) {
            this.binding = value;
            return this;
        }

        public Builder workspace(SessionWorkspace value) {
            this.workspace = value;
            return this;
        }

        public Builder status(SessionStatus value) {
            this.status = value;
            return this;
        }

        public Builder createdAt(Instant value) {
            this.createdAt = value;
            return this;
        }

        public Builder lastOpenedAt(Instant value) {
            this.lastOpenedAt = value;
            return this;
        }

        public Builder lastExitCode(Optional<Integer> value) {
            this.lastExitCode = value;
            return this;
        }

        public Builder pr(PrLink value) {
            this.pr = value;
            return this;
        }

        public Builder namePinned(boolean value) {
            this.namePinned = value;
            return this;
        }

        public Builder forkedFrom(Optional<ManagedSessionId> value) {
            this.forkedFrom = value;
            return this;
        }

        public Builder evalMode(boolean value) {
            this.evalMode = value;
            return this;
        }

        public Builder workflowId(Optional<WorkflowId> value) {
            this.workflowId = value;
            return this;
        }

        public Builder startedWithTask(boolean value) {
            this.startedWithTask = value;
            return this;
        }

        public Builder flagged(boolean value) {
            this.flagged = value;
            return this;
        }

        /**
         * Binds this session to a workspace box (making the row remote), or
         * clears the binding (making it local). Setting it rewrites the
         * workspace to the box's placeholder root at {@code build()} — see
         * the class doc.
         */
        public Builder workspaceBox(Optional<WorkspaceBoxBinding> value) {
            this.workspaceBox = value;
            return this;
        }

        public Builder targetPullRequest(Optional<PullRequestTarget> value) {
            this.targetPullRequest = value;
            return this;
        }

        public Builder purpose(SessionPurpose value) {
            this.purpose = value;
            return this;
        }

        public Builder reviewSession(boolean value) {
            this.reviewSession = value;
            return this;
        }

        public ManagedAgentSession build() {
            return new ManagedAgentSession(id, repositoryId, displayName, binding, workspace, status,
                    createdAt, lastOpenedAt, lastExitCode, pr, namePinned, forkedFrom, evalMode, workflowId,
                    startedWithTask, flagged, workspaceBox, targetPullRequest, purpose, reviewSession);
        }
    }
}
