package app.drydock.mcp;

import app.drydock.domain.HandoffBrief;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.Workflow;
import app.drydock.domain.WorkflowBrief;
import app.drydock.mcp.AnnotationLines.LineRef;
import app.drydock.mcp.McpSessionContext.RenameOutcome;
import app.drydock.git.UnifiedDiff;
import app.drydock.review.AnnotationStatus;
import app.drydock.review.ChangeGraph;
import app.drydock.review.HunkDigest;
import app.drydock.review.HunkIds;
import app.drydock.review.OutOfDiffFanIn;
import app.drydock.review.ReadingPath;
import app.drydock.review.PendingQuestions;
import app.drydock.review.RecheckAssessment;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.ReviewScope;
import app.drydock.review.ReviewVerdict;
import app.drydock.review.Sections;
import app.drydock.review.Severity;
import app.drydock.review.SymbolScan;
import app.drydock.review.tour.AnchorIndex;
import app.drydock.review.tour.CheckProgress;
import app.drydock.review.tour.HunkOverride;
import app.drydock.review.tour.HunkTake;
import app.drydock.review.tour.ImpactNote;
import app.drydock.review.tour.ReviewTour;
import app.drydock.review.tour.StepGrading;
import app.drydock.review.tour.TourAnchor;
import app.drydock.review.tour.TourCheck;
import app.drydock.review.tour.TourCodec;
import app.drydock.review.tour.TourFingerprint;
import app.drydock.review.tour.TourMerge;
import app.drydock.review.tour.TourRecord;
import app.drydock.review.tour.TourStep;
import app.drydock.review.tour.TourValidator;
import app.drydock.state.json.JsonParseException;
import app.drydock.state.json.JsonParser;
import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonValue.JsonArray;
import app.drydock.state.json.JsonValue.JsonBoolean;
import app.drydock.state.json.JsonValue.JsonNull;
import app.drydock.state.json.JsonValue.JsonNumber;
import app.drydock.state.json.JsonValue.JsonObject;
import app.drydock.state.json.JsonValue.JsonString;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Dispatches MCP tool calls to {@link McpSessionContext} and adapts the
 * answers into {@link JsonValue}.
 *
 * <p>It owns no domain <em>resolution</em>: it never derives a path, names a
 * repository, or decides what a worktree or an annotation is -- every tool
 * resolves the caller's repository through the context first, and anything the
 * context can answer, the context answers. That boundary is load-bearing, and
 * has been enforced against this class before: an earlier revision filtered
 * annotations by session id here, duplicating a contract {@code
 * McpSessionContext.annotations(caller)} already guarantees, and the fix was to
 * make the context honour its contract rather than to re-check it here.</p>
 *
 * <p>It <em>does</em> enforce cross-cutting policy at the boundary, which is
 * deliberate and is not domain resolution: the spawn grant and creation budget
 * ({@link McpSessionRegistry}), and argument validation that must happen before
 * anything downstream runs ({@link BranchNames}, {@link PromptSafety}). These
 * live here because they gate the call itself -- a refused branch name must
 * never reach git, and a forbidden session must learn nothing from probing
 * arguments -- so pushing them into the context would mean every
 * implementation had to repeat them.</p>
 *
 * <p>Trust model, stated where it is decided: every live session's token can
 * act on EVERY registered repository, not just its own -- {@code
 * worktree_create} and {@code session_start} take a {@code repo} name (see
 * {@link #resolveTarget}) and can drive git in any registered repository.
 * This widening from per-session confinement is deliberate: an agent asked to
 * work across repositories must be able to target the other one by name,
 * and the tokens are loopback-bound per hosted session. A confused or
 * prompt-injected agent can therefore still drive git in repositories its
 * own session has nothing to do with; scoping that per repository (an allow
 * flag per registration) is the designed-in next step if that ever matters
 * in practice.</p>
 *
 * <p>The task tools are the one surface this router does not itself
 * implement: they ride an optional {@link TaskTools} delegate, and the
 * router's part is routing only -- the allowed set alone decides both their
 * listing and their call, a router without the delegate treats a task name
 * like any other unknown tool, and routing them adds names, never
 * privileges (P7: {@code session_start}/{@code worktree_create} stay
 * exactly as forbidden as before).</p>
 *
 * <p>The babysitting tools ride a second optional delegate, {@link
 * BabysitTools}, under exactly the same rules; the router adds only the
 * live-session check before handing them over.</p>
 */
public final class McpToolRouter {

    private static final Logger LOG = Logger.getLogger(McpToolRouter.class.getName());

    private final McpSessionContext context;
    private final McpSessionRegistry registry;
    private final Function<UnifiedDiff, ChangeGraph> graphBuilder;
    private volatile Set<String> allowedTools;

    /** Local editor-answer delegate ({@link #serveEditorAskAnswer}); null: tool neither listed nor served. */
    private volatile EditorAskAnswerDelegate editorAsk;

    /** Local on-demand IDE project opener ({@link #serveIdeProjectOpener}); null: tool neither listed nor served. */
    private volatile IdeProjectOpenerDelegate ideProjectOpener;

    /**
     * The optional task-tool delegate (T11): null on every router built the
     * pre-task way. Null means a task tool name is not one of this router's
     * tools at all -- the constructor rejects it in an allowed set, it is
     * never advertised, and a call refuses on the wire -- so behavior for
     * every existing client is byte-identical.
     */
    private final TaskTools taskTools;

    /**
     * The optional babysitting delegate: null on every router built without
     * it, with exactly the task delegate's semantics -- a babysit name is
     * then not one of this router's tools at all.
     */
    private final BabysitTools babysitTools;

    /** The ten {@code review_*} tools, for a router that serves review only. */
    public static final Set<String> REVIEW_TOOLS = Set.of(
            "review_comments", "review_reply", "review_scope", "review_tour", "review_check",
            "review_finding", "review_answer", "review_ask_answer", "review_state",
            "review_recheck");

    /**
     * The review tools plus {@code session_rename}: an agent reviewing here
     * may also relabel its own session as the conversation finds its shape.
     * The other session tools stay unserved -- the IDE handles session
     * lifecycle through its own UI, not through the agent's MCP.
     */
    public static final Set<String> REVIEW_TOOLS_AND_RENAME;
    static {
        Set<String> union = new LinkedHashSet<>(REVIEW_TOOLS);
        union.add("session_rename");
        REVIEW_TOOLS_AND_RENAME = Set.copyOf(union);
    }

    /** Every tool name {@link #call} dispatches, advertised or not. */
    private static final Set<String> ALL_TOOLS = Set.of(
            "review_comments", "review_reply", "review_scope", "review_tour", "review_check",
            "review_finding", "review_answer", "review_ask_answer", "review_state",
            "review_recheck", "worktree_create", "session_start", "session_rename",
            "session_reclaim", "session_handoff", "repos_list", "sessions_list");

    /**
     * The task tools (D14/P7), served only by a router built with BOTH a
     * {@link TaskTools} delegate and these names in its allowed set. A null
     * delegate keeps a task name outside the router entirely -- not listed,
     * not callable, refused on the wire exactly like any other name the
     * allowed set does not carry -- so every pre-task constructor and client
     * is unaffected. Enabling them widens nothing else (P7): the allowlist
     * decision for every other tool, {@code session_start} and {@code
     * worktree_create} included, is made from the same set as before.
     */
    public static final Set<String> TASK_TOOLS = Set.of(
            "task_get", "task_list", "task_search", "task_update", "task_create", "task_claim");

    /**
     * The babysitting tools (docs/BabysittingSessions.md), served only by a
     * router built with a {@link BabysitTools} delegate AND these names in
     * its allowed set -- the same opt-in, name-adding-only rule as {@link
     * #TASK_TOOLS}. Listed to every session like every tool here; the
     * delegate gates {@code ci_rerun} and {@code babysit_escalate} by the
     * caller's persisted pairing, not by listing.
     */
    public static final Set<String> BABYSIT_TOOLS = Set.copyOf(BabysitTools.NAMES);

    /**
     * One scope's change graph and out-of-diff caller scan, keyed by the diff
     * they were computed from, and shared by every {@code review_scope}
     * include built on them ({@code sections}, {@code impact}): asking for
     * both, together or in turn, builds the graph and greps once.
     *
     * <p>Without it, every {@code review_scope} call that asks for {@code
     * sections} rebuilds the whole {@link ChangeGraph} AND spawns a fresh
     * full-worktree {@code git grep} -- so an agent polling during a review
     * runs one 30s-bounded grep per poll, concurrently with the board's own.
     * One duplicate scan across the UI/MCP boundary is the price of these
     * two surfaces having no common owner; one per poll is not.</p>
     *
     * <p>Keyed on the diff INSTANCE, the same identity test the board's
     * graph cache uses: a re-read that produced a genuinely new diff gets a
     * genuinely new grouping, and a repeated read of the same one does not
     * pay twice. Concurrent because MCP calls arrive on the server's threads,
     * not on one.</p>
     *
     * <p>Unbounded, and blind to the worktree changing under a diff it has
     * already grouped -- deliberately, because both are true of the board's
     * own graph and fan-in caches too, and one entry per live scope with a
     * new diff instance on every re-read is not a leak worth a second
     * eviction policy. If that ever stops holding it stops holding in both
     * places at once, which is the point of matching them.</p>
     */
    private final Map<String, GraphCacheEntry> graphByScope = new ConcurrentHashMap<>();

    /** One completed {@link #graphFor} result, keyed by what it was computed from. */
    private record GraphCacheEntry(UnifiedDiff diff, ChangeGraph graph, OutOfDiffFanIn.Result fanIn) {
    }

    public McpToolRouter(McpSessionContext context, McpSessionRegistry registry) {
        this(context, registry, ChangeGraph::of, ALL_TOOLS, null, null);
    }

    /**
     * Builds a router that serves only {@code allowedTools}: {@link
     * #toolDescriptors()} lists just the allowed tools that have a descriptor,
     * and {@link #call} answers any other name with the same "Unknown tool"
     * error as a name that does not exist.
     *
     * @throws IllegalArgumentException if a name is not a tool {@link #call} dispatches
     */
    public McpToolRouter(McpSessionContext context, McpSessionRegistry registry,
                         Set<String> allowedTools) {
        this(context, registry, ChangeGraph::of, allowedTools, null, null);
    }

    /**
     * Test seam: swaps how a scope's {@link ChangeGraph} is built (mirrors
     * {@code GitStatusService}'s ssh-executable constructor). Package-private
     * -- its only reason to exist is letting a test count builds, or fail
     * them, without a mocking library; production callers always get the
     * real, blocking {@link ChangeGraph#of}.
     */
    McpToolRouter(McpSessionContext context, McpSessionRegistry registry,
                  Function<UnifiedDiff, ChangeGraph> graphBuilder) {
        this(context, registry, graphBuilder, ALL_TOOLS, null, null);
    }

    /**
     * Builds a full router that also serves the task tools through
     * {@code taskTools}: they are advertised and callable, and nothing else
     * changes -- every other tool sits behind the same allowlist decision a
     * delegate-less router makes (P7).
     *
     * @throws NullPointerException if {@code taskTools} is null (use a
     *         delegate-less constructor for a router without task tools)
     */
    public McpToolRouter(McpSessionContext context, McpSessionRegistry registry, TaskTools taskTools) {
        this(context, registry, ChangeGraph::of, allToolsAndTasks(),
                Objects.requireNonNull(taskTools, "taskTools"), null);
    }

    /**
     * Builds a router that serves {@code allowedTools}, which may name task
     * tools only because {@code taskTools} serves them: the allowlist gates
     * both the listing and the call of each task tool, exactly as it gates
     * every other tool, and adding task names changes no other allowlist
     * decision (P7).
     *
     * @throws IllegalArgumentException if a name is not a tool {@link #call} dispatches
     */
    public McpToolRouter(McpSessionContext context, McpSessionRegistry registry,
                         Set<String> allowedTools, TaskTools taskTools) {
        this(context, registry, ChangeGraph::of, allowedTools,
                Objects.requireNonNull(taskTools, "taskTools"), null);
    }

    /**
     * Builds a router that serves {@code allowedTools} with the babysitting
     * delegate, and the task delegate when {@code taskTools} is non-null:
     * an allowed set may name {@link #BABYSIT_TOOLS} only because {@code
     * babysitTools} serves them (and task tools only with a task delegate),
     * and adding them changes no other allowlist decision.
     *
     * @throws NullPointerException if {@code babysitTools} is null
     * @throws IllegalArgumentException if a name is not a tool {@link #call} dispatches
     */
    public McpToolRouter(McpSessionContext context, McpSessionRegistry registry,
                         Set<String> allowedTools, TaskTools taskTools, BabysitTools babysitTools) {
        this(context, registry, ChangeGraph::of, allowedTools, taskTools,
                Objects.requireNonNull(babysitTools, "babysitTools"));
    }

    private McpToolRouter(McpSessionContext context, McpSessionRegistry registry,
                          Function<UnifiedDiff, ChangeGraph> graphBuilder,
                          Set<String> allowedTools,
                          TaskTools taskTools,
                          BabysitTools babysitTools) {
        this.context = context;
        this.registry = registry;
        this.graphBuilder = graphBuilder;
        this.taskTools = taskTools;
        this.babysitTools = babysitTools;
        this.allowedTools = Set.copyOf(allowedTools);
        Set<String> dispatchable = dispatchableTools();
        for (String name : this.allowedTools) {
            if (!dispatchable.contains(name)) {
                throw new IllegalArgumentException("Not a tool of this router: " + name);
            }
        }
    }

    /**
     * Every tool name this router's {@link #call} can dispatch: the shared
     * set, plus the task tools only when the delegate that serves them is
     * present. This is the P7 boundary in one place -- a task name joins the
     * dispatch table as a NEW entry, never as a widening of any existing
     * one.
     */
    private Set<String> dispatchableTools() {
        Set<String> base = taskTools == null ? ALL_TOOLS : allToolsAndTasks();
        if (babysitTools == null) {
            return base;
        }
        return Stream.concat(base.stream(), BABYSIT_TOOLS.stream()).collect(Collectors.toUnmodifiableSet());
    }

    /** The full shared set plus the task tools, for a task-enabled router. */
    private static Set<String> allToolsAndTasks() {
        return Stream.concat(ALL_TOOLS.stream(), TASK_TOOLS.stream())
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Opts a local router into exactly {@code editor_ask_answer} via {@code delegate}; once per router. */
    public synchronized void serveEditorAskAnswer(EditorAskAnswerDelegate delegate) {
        if (editorAsk != null) {
            throw new IllegalStateException("editor_ask_answer delegate already set");
        }
        allowedTools = Stream.concat(allowedTools.stream(), Stream.of(EditorAskAnswerDelegate.TOOL_NAME))
                .collect(Collectors.toUnmodifiableSet());
        editorAsk = Objects.requireNonNull(delegate, "delegate");
    }

    /** Opts a local router into exactly {@code ide_open_project} via {@code delegate}; once per router. */
    public synchronized void serveIdeProjectOpener(IdeProjectOpenerDelegate delegate) {
        if (ideProjectOpener != null) {
            throw new IllegalStateException("ide_open_project delegate already set");
        }
        allowedTools = Stream.concat(allowedTools.stream(), Stream.of(IdeProjectOpenerDelegate.TOOL_NAME))
                .collect(Collectors.toUnmodifiableSet());
        ideProjectOpener = Objects.requireNonNull(delegate, "delegate");
    }

    /** Whether {@link #call} serves {@code tool}: true only for a name in this router's allowed set. */
    public boolean serves(String tool) {
        return allowedTools.contains(tool);
    }

    public List<JsonValue> toolDescriptors() {
        List<JsonValue> descriptors = new ArrayList<>(allDescriptors().stream()
                .filter(d -> d instanceof JsonObject o
                        && o.members().get("name") instanceof JsonString n
                        && allowedTools.contains(n.value()))
                .toList());
        if (taskTools != null) {
            // The allowlist gates the task tools' listing exactly as it
            // gates their calls (T11): a task name the allowed set does not
            // carry is not advertised at all. The filter mirrors the one
            // above rather than sharing it, so the pre-task path stays
            // byte-for-byte what it was.
            descriptors.addAll(taskTools.toolDescriptors().stream()
                    .filter(d -> d instanceof JsonObject o
                            && o.members().get("name") instanceof JsonString n
                            && allowedTools.contains(n.value()))
                    .toList());
        }
        if (babysitTools != null) {
            descriptors.addAll(babysitTools.toolDescriptors().stream()
                    .filter(d -> d instanceof JsonObject o
                            && o.members().get("name") instanceof JsonString n
                            && allowedTools.contains(n.value()))
                    .toList());
        }
        if (editorAsk != null) {
            descriptors.add(EditorAskAnswerDelegate.descriptor());
        }
        if (ideProjectOpener != null) {
            descriptors.add(IdeProjectOpenerDelegate.descriptor());
        }
        return descriptors;
    }

    private List<JsonValue> allDescriptors() {
        return List.of(
                descriptor("review_comments",
                        "Lists the open (OPEN or SENT) review threads of every review scope this session "
                                + "may address, with the base branch, decoded line number, and a "
                                + "working-tree excerpt so an agent can re-locate each comment as its own "
                                + "edits shift line numbers.",
                        JsonObject.empty()
                                .put("scopeId", schemaString("Review scope handle to filter by. Omit for "
                                        + "every scope this session may address."))),
                descriptor("review_reply",
                        "Appends a Claude-authored note to a review thread. Pass addressed: true to claim "
                                + "the thread as ADDRESSED; the human still confirms with RESOLVED. "
                                + "Refused outright for threads already RESOLVED or FIXED.",
                        JsonObject.empty()
                                .put("id", schemaString("Id of the finding to reply to."))
                                .put("scopeId", schemaString("Review scope handle the finding belongs to. "
                                        + "Required only when the same id exists in more than one scope "
                                        + "this session may address."))
                                .put("note", schemaString("Reply text to append to the thread."))
                                .put("addressed", schemaBoolean("Whether to mark the thread ADDRESSED. "
                                        + "Defaults to false.")),
                        "id", "note"),
                descriptor("review_scope",
                        "Reads a review scope: its identity, the changed files, and the diff hunks with "
                                + "stable line keys. In the identity, worktree is the checkout whose changes "
                                + "are reviewed (null when the scope has no checkout); repoRoot is the "
                                + "repository's main checkout, not where the changes are. Paged -- pass the "
                                + "returned cursor to continue. Every anchor in review_finding is one of "
                                + "these line keys.",
                        JsonObject.empty()
                                .put("scopeId", schemaString("Review scope handle to read."))
                                .put("cursor", schemaString("Resume token from a previous page. Omit to start."))
                                .put("maxBytes", schemaString("Byte budget for this page; default "
                                        + DEFAULT_SCOPE_BYTES + "."))
                                .put("include", schemaString("Optional extras, comma-separated. "
                                        + "\"instructions\" returns, on the first page only, "
                                        + "{version, mode, text}: drydock's output rules for the tour or "
                                        + "sections review (the mode is fixed by drydock, not chosen here), "
                                        + "charged to the same budget and returned whole. "
                                        + "\"sections\" returns drydock's computed grouping: "
                                        + "accept and name it, or regroup deliberately. "
                                        + "\"impact\" returns, per changed declaration, its callers "
                                        + "outside the change (each carries bound: true when scoped "
                                        + "analysis tied it to THIS declaration -- a real reference -- "
                                        + "and false for a name match, the honest default; a "
                                        + "file that declares a symbol of its own with the same name is "
                                        + "already dropped, and a symbol whose attributable occurrences "
                                        + "are too many to list comes as tooCommonToAttribute, a count) "
                                        + "and whether its declaration changed while call sites were "
                                        + "not edited.")),
                        "scopeId"),
                descriptor("review_tour",
                        "Posts the guided tour of a scope: ordered steps a human walks in full files. Validated "
                                + "against the review diff and stored only if valid; on rejection nothing is stored "
                                + "and every problem is listed. Every changed row must lie in some step's anchor; "
                                + "each step needs a narrative. In an educational tour (kind tour, the default) "
                                + "each step needs at least one check, each check at least one alternate; in a "
                                + "section-based review (kind sections) no step carries a check. Anchor keys are line keys from review_scope (n<newLine> or "
                                + "o<oldLine>); answer is a 0-based index into choices. With onlySteps true, "
                                + "the steps sent replace the stored stale steps with the same id and the rest "
                                + "are appended; naming a step that is not stale is rejected. Unsent steps keep "
                                + "their progress, and the merged tour is validated as a whole.",
                        JsonObject.empty()
                                .put("scopeId", schemaString("Review scope handle."))
                                .put("steps", schemaArray("Array of {id, title, narrative (<=1000 chars: "
                                        + "lead with the step's one main point, active voice, define terms at "
                                        + "first use, and explain before the check asks), "
                                        + "anchors[{file, startKey, endKey?, note? (<=400 chars: the one claim this "
                                        + "range supports, shown under its last row)}], "
                                        + "impactNotes?[{file, line, text}] (at most 8 per step; name-match "
                                        + "searches are not evidence -- read each location you cite and "
                                        + "confirm it genuinely references the change's declaration before "
                                        + "writing a note), "
                                        + "checks[{id, kind: predict (answerable from the removed and surrounding code: "
                                        + "the step's added lines stay hidden until it is answered, and a predict "
                                        + "on a step whose rows are all added is rejected)|trace (about the added "
                                        + "lines; hides nothing)|risk, prompt (answerable from what the "
                                        + "tour explains or from code the reviewer can see -- never from "
                                        + "outside knowledge the tour has not taught), choices?[{text, at?{file, "
                                        + "line}}] (exactly 2-4, not for risk), answer? (0-based, not for risk), "
                                        + "explanation, and alternates: at least one ALTERNATE CHECK, the same "
                                        + "object minus id (a different id), minus alternates: {id, kind, "
                                        + "prompt, explanation, choices?, answer?} -- the alternate needs its "
                                        + "own prompt/explanation/choices/answer, omitting them is rejected}], "
                                        + "dependsOn?[step id] (the earlier steps this one builds on; "
                                        + "steps are in dependency order, so each id names a step "
                                        + "before this one), "
                                        + "diagram?{caption, stages: up to 4 monospace text stages, "
                                        + "each continuing the drawing above it, revealed one per "
                                        + "click -- draw with spaces, never tabs (a tab stops "
                                        + "wherever the panel font says), keep lines under 100 chars}"
                                        + "]}; at most 40 steps, 6 checks each. checks may be omitted, and must be "
                                        + "for kind sections."))
                                .put("takes", schemaArray("Array of {hunkId (from review_scope), does (<=400 "
                                        + "chars: what the hunk does, one or two plain sentences), alignment: "
                                        + "aligned|partial|diverges|context (how it relates to the intent; context "
                                        + "for a hunk that only supports others), alignmentNote? (<=300 chars: why, "
                                        + "when not plainly aligned), redFlags?[{text (<=300 chars), findingId? (a "
                                        + "finding you posted with review_finding)}] (at most 5)}: your take on each "
                                        + "hunk, at most one per hunk. A take replaces your earlier take on the same "
                                        + "hunk; takes on other hunks stay."))
                                .put("intent", schemaString("One sentence: what the change sets out to do, "
                                        + "as the author intends it (<=1000 chars). Shown above the tour's "
                                        + "sections. With onlySteps, the stored intent stays unless this is sent."))
                                .put("kind", schemaString("tour (the default: the educational tour, every step "
                                        + "with checks) or sections (the section-based review: the change grouped "
                                        + "into sections in reading order, no checks). With onlySteps, it must be "
                                        + "the stored tour's kind."))
                                .put("onlySteps", schemaBoolean("Merge these steps into the stored tour instead "
                                        + "of replacing it: re-issue stale steps, add steps for uncovered hunks. "
                                        + "Needs a stored tour.")),
                        "scopeId", "steps"),
                descriptor("review_check",
                        "Judges the reviewer's free-text answer to a risk check, read from review_state "
                                + "tour.awaitingAgent. Verdict holds, partly or doesNotHold, with a one-line "
                                + "reason the reviewer will see.",
                        JsonObject.empty()
                                .put("scopeId", schemaString("Review scope handle."))
                                .put("checkId", schemaString("The risk check being judged."))
                                .put("verdict", schemaString("holds, partly or doesNotHold."))
                                .put("reason", schemaString("One line the reviewer will read.")),
                        "scopeId", "checkId", "verdict", "reason"),
                descriptor("review_finding",
                        "Records findings against a scope. Idempotent on finding id: a re-run upserts, so "
                                + "existing threads, human severity overrides, resolutions and triage survive. A "
                                + "patch is a PROPOSAL -- drydock never applies one; the human clicks Apply. "
                                + "Findings land as proposals; the human confirms or dismisses each.",
                        JsonObject.empty()
                                .put("scopeId", schemaString("Review scope handle."))
                                .put("findings", schemaArray("Array of {id, anchor?{file, "
                                        + "startKey, endKey?}, severity, confidence, title?, body, "
                                        + "evidence?, patch?, deviatesFrom?, asks?, withheldBy?, source?}. Leave "
                                        + "anchor out for a finding about the change as a whole (its "
                                        + "approach, a missing test, the PR description), which no line "
                                        + "carries; such a finding is never withheld. source: \"sphinx\" "
                                        + "for a finding copied from a Sphinx review's report, so the "
                                        + "reviewer sees Sphinx found it; omit it for your own.")),
                        "scopeId", "findings"),
                descriptor("review_answer",
                        "Answers a human message in a finding's thread. proposeSeverity and proposeResolve "
                                + "are SUGGESTIONS: the store changes only when the human accepts.",
                        JsonObject.empty()
                                .put("scopeId", schemaString("Review scope handle."))
                                .put("findingId", schemaString("Finding whose thread to answer."))
                                .put("body", schemaString("The answer."))
                                .put("proposeSeverity", schemaString("Severity to suggest: blocking, "
                                        + "question, deviation or nit."))
                                .put("proposeResolve", schemaBoolean("Suggest that the human resolve it.")),
                        "scopeId", "findingId", "body"),
                descriptor("review_ask_answer",
                        "Answers a peek question the reviewer asked from the review board (the "
                                + "prompt named a questionId). One call closes the question; the "
                                + "reviewer reads the answer beside the code they asked about, not "
                                + "in this conversation.",
                        JsonObject.empty()
                                .put("questionId", schemaString("The ask-N id the question's prompt named."))
                                .put("answer", schemaString("The answer. Plain text.")),
                        "questionId", "answer"),
                descriptor("review_state",
                        "What the human has done so far on a scope: per-finding severity/resolution/threads, "
                                + "tour progress, and whether the review was submitted. Read this before a "
                                + "re-run so settled findings are not re-flagged.",
                        JsonObject.empty().put("scopeId", schemaString("Review scope handle.")),
                        "scopeId"),
                descriptor("review_recheck",
                        "Assesses whether a base move still leaves already-settled hunks valid. "
                                + "affected=true marks them stale; affected=false is ADVICE and "
                                + "never clears a human's verdict. Drydock derives which base "
                                + "move each hunk is being asked about -- the base its own verdict "
                                + "was recorded against, against the scope's base now -- so a hunk "
                                + "with no verdict has nothing to recheck and is refused.",
                        JsonObject.empty()
                                .put("scopeId", schemaString("Review scope handle."))
                                .put("assessments", schemaArray("Array of {hunkId, affected, why}. "
                                        + "hunkId is a hunk id from review_scope; affected is a "
                                        + "real boolean, not \"true\"; why is REQUIRED whenever "
                                        + "affected is true -- it is the reason a human is shown "
                                        + "for re-reading the hunk.")),
                        "scopeId", "assessments"),
                descriptor("worktree_create",
                        "Creates a worktree in a repository: a new branch by default, or a "
                                + "checkout of a branch that already exists when 'existing' is true. An existing "
                                + "branch must not be checked out in another worktree. Pass repo to work in "
                                + "another registered repository; omit it for this session's own.",
                        JsonObject.empty()
                                .put("branch", schemaString("Branch name. With existing=true, names a branch that "
                                        + "already exists -- local, or remote-tracking, which is adopted as a local "
                                        + "tracking branch."))
                                .put("repo", schemaString("Name of the registered repository to create the "
                                        + "worktree in, as repos_list reports it. Omit for this session's own "
                                        + "repository. Remote repositories cannot host worktrees."))
                                .put("existing", schemaBoolean("Check out an existing branch instead of creating one. "
                                        + "Defaults to false. Cannot be combined with start_point."))
                                .put("start_point", schemaString("Optional start point (commit-ish) for the new "
                                        + "branch. Only valid when existing is false.")),
                        "branch"),
                descriptor("session_start",
                        "Starts a new managed session in a worktree. The "
                                + "started session may not itself start further sessions. Pass repo to open it "
                                + "in another registered repository; omit it for this session's own.",
                        JsonObject.empty()
                                .put("worktree_path", schemaString("Path of the worktree to open the session in."))
                                .put("repo", schemaString("Name of the registered repository the worktree belongs "
                                        + "to, as repos_list reports it. Omit for this session's own repository. "
                                        + "The path must be a worktree of that repository -- e.g. one just created "
                                        + "with worktree_create."))
                                .put("prompt", schemaString("Optional prompt to seed the new session with.")),
                        "worktree_path"),
                descriptor("session_rename",
                        "Renames this session's own tab, which the human is watching. Call it as soon as "
                                + "you know what the work actually is -- a short title naming the work, not "
                                + "the branch -- and again if the work turns out to be something else. "
                                + "Refused if the human named this session, or if another session in this "
                                + "repository already has that title.",
                        JsonObject.empty()
                                .put("title", schemaString("Short title naming the work; at most 60 "
                                        + "characters, one line.")),
                        "title"),
                descriptor("session_handoff",
                        "Records what this session would tell a successor, so the human can hand the work "
                                + "to a different agent at any moment. Keep it current as you work -- you "
                                + "are writing for whoever picks this up, not for the human. Every call "
                                + "REPLACES the whole brief: an omitted optional slot is cleared, not kept. "
                                + "Pass \"workflow\": true to write the calling session's workflow brief "
                                + "instead (requires the session to be a workflow member).",
                        JsonObject.empty()
                                .put("goal", schemaString("What this session is trying to achieve."))
                                .put("nextStep", schemaString("What the successor should do first."))
                                .put("approach", schemaString("The shape of the current solution."))
                                .put("decisions", schemaString("Choices made, and why."))
                                .put("ruledOut", schemaString("What was tried or considered and rejected, "
                                        + "with the reason -- the part a successor cannot reconstruct "
                                        + "from the code."))
                                .put("corrections", schemaString("What the human pushed back on."))
                                .put("workflow", schemaBoolean("When true, write the calling session's "
                                        + "workflow brief instead of its per-session brief.")),
                        "goal", "nextStep"),
                descriptor("repos_list",
                        "Lists every repository registered in Drydock, with git state for local repositories.",
                        JsonObject.empty()),
                descriptor("sessions_list",
                        "Lists every managed session across the workspace, flagging the caller's own session.",
                        JsonObject.empty())
        );
    }

    public JsonValue call(ManagedSessionId caller, String tool, JsonValue arguments) throws McpToolException {
        return call(caller, -1, tool, arguments);
    }

    /** As {@link #call(ManagedSessionId, String, JsonValue)}, with the generation frozen at authentication. */
    public JsonValue call(ManagedSessionId caller, long generation, String tool, JsonValue arguments)
            throws McpToolException {
        if (EditorAskAnswerDelegate.TOOL_NAME.equals(tool) && editorAsk != null) {
            return EditorAskAnswerDelegate.invoke(editorAsk, caller, generation, arguments);
        }
        if (IdeProjectOpenerDelegate.TOOL_NAME.equals(tool) && ideProjectOpener != null) {
            return IdeProjectOpenerDelegate.invoke(ideProjectOpener, caller);
        }
        if (!allowedTools.contains(tool)) {
            throw new McpToolException("Unknown tool: " + tool);
        }
        return switch (tool) {
            case "review_comments" -> reviewComments(caller, arguments);
            case "review_reply" -> reviewReply(caller, arguments);
            case "review_scope" -> reviewScope(caller, arguments);
            case "review_tour" -> reviewTour(caller, arguments);
            case "review_check" -> reviewCheck(caller, arguments);
            case "review_finding" -> reviewFinding(caller, arguments);
            case "review_answer" -> reviewAnswer(caller, arguments);
            case "review_ask_answer" -> reviewAskAnswer(caller, arguments);
            case "review_state" -> reviewState(caller, arguments);
            case "review_recheck" -> reviewRecheck(caller, arguments);
            case "worktree_create" -> worktreeCreate(caller, arguments);
            case "session_start" -> sessionStart(caller, arguments);
            case "session_rename" -> sessionRename(caller, arguments);
            case "session_reclaim" -> sessionReclaim(caller, arguments);
            case "session_handoff" -> sessionHandoff(caller, arguments);
            case "repos_list" -> reposList(caller);
            case "sessions_list" -> sessionsList(caller);
            case "task_get", "task_list", "task_search", "task_update", "task_create",
                    "task_claim" -> taskCall(caller, tool, arguments);
            case "babysit_start", "ci_rerun", "babysit_escalate" -> babysitCall(caller, tool, arguments);
            default -> throw new McpToolException("Unknown tool: " + tool);
        };
    }

    /**
     * A numeric argument that may arrive as a JSON number or, from a client
     * that stringifies everything, as a numeric string. Anything else falls
     * back rather than failing the call: a malformed budget is not worth
     * refusing a whole page over.
     */
    private static int optionalIntArg(JsonObject args, String key, int fallback) {
        if (args.get(key) instanceof JsonNumber number) {
            return number.asInt();
        }
        if (args.get(key) instanceof JsonString text) {
            try {
                return Integer.parseInt(text.value().strip());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
        return fallback;
    }

    /** Default byte budget for one {@code review_scope} page (schema §1). */
    static final int DEFAULT_SCOPE_BYTES = 24_000;

    /** Ceiling on a caller-supplied budget, so one call cannot ask for the whole diff at once. */
    private static final int MAX_SCOPE_BYTES = 256_000;

    // ---- the review surface (Review MCP schema) -------------------------

    /**
     * Resolves the scope a call names, or refuses. Unknown and forbidden are
     * one message on purpose: an agent must not be able to discover that a
     * scope exists by probing handles.
     */
    private ReviewScope requireScope(ManagedSessionId caller, JsonObject args) throws McpToolException {
        String scopeId = requiredStringArg(args, "scopeId");
        return context.reviewScope(scopeId, caller)
                .orElseThrow(() -> new McpToolException(
                        "No review scope '" + scopeId + "' is addressable by this session. A scope is "
                                + "addressable only when it is bound to this session -- review is hosted "
                                + "by the session that owns the checkout."));
    }

    private JsonValue reviewScope(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        ReviewScope scope = requireScope(caller, args);

        int maxBytes = Math.clamp(optionalIntArg(args, "maxBytes", DEFAULT_SCOPE_BYTES),
                1_000, MAX_SCOPE_BYTES);
        Optional<String> cursor = optionalStringArg(args, "cursor");
        UnifiedDiff diff = context.reviewDiff(scope);

        // Computed only on the FIRST page of a read (cursor absent), and only
        // when asked: ChangeGraph.of parses every changed file and can trigger
        // a first-time native grammar load, so it must never be a cost a plain
        // review_scope call pays, and a multi-page read must not pay it again
        // on every page for a payload that would not have changed anyway.
        Set<String> includes = cursor.isEmpty() ? includes(args) : Set.of();
        Optional<GraphCacheEntry> graph = includes.contains("sections") || includes.contains("impact")
                ? graphFor(scope, diff)
                : Optional.empty();
        Optional<JsonValue> sectionsJson = includes.contains("sections")
                ? graph.flatMap(entry -> computeSections(scope, diff, entry))
                : Optional.empty();
        Optional<JsonValue> impactJson = includes.contains("impact")
                ? graph.map(entry -> ImpactJson.toJson(entry.graph(), entry.fanIn()))
                : Optional.empty();
        // Charged against the SAME budget as hunks, not on top of it: sections
        // overlap by design (a shared foundation file appears in every section
        // that needs it), so their payload scales as sections x shared files,
        // not by file count the way scope/files/priorThreads do -- an
        // unaccounted addition here could dwarf a small maxBytes with no
        // signal at all.
        // Impact is charged the same way, for the same reason: it scales with
        // the number of changed declarations and their callers, not files.
        int sectionsBytes = sectionsJson.map(ReviewToolCodec::approximateBytes).orElse(0);
        int impactBytes = impactJson.map(ReviewToolCodec::approximateBytes).orElse(0);
        // Instructions are authorized by the live-session and scope checks above and
        // are charged like sections; the mode is the context's, never an argument.
        Optional<JsonValue> instructionsJson = includes.contains("instructions")
                ? Optional.of(instructionsJson(scope, caller))
                : Optional.empty();
        int instructionsBytes = instructionsJson.map(ReviewToolCodec::approximateBytes).orElse(0);
        int hunkBudget = Math.max(0, maxBytes - sectionsBytes - impactBytes - instructionsBytes);
        ReviewToolCodec.ScopePage page = ReviewToolCodec.pageHunks(diff, cursor, hunkBudget);

        JsonObject result = JsonObject.empty()
                .put("scope", ReviewToolCodec.scopeToJson(scope))
                .put("files", ReviewToolCodec.filesToJson(diff))
                .put("hunks", new JsonArray(page.hunks()))
                .put("cursor", page.cursor()
                        .<JsonValue>map(JsonString::new)
                        .orElse(JsonNull.INSTANCE));
        if (page.truncatedHunk()) {
            result.put("truncated", new JsonBoolean(true));
        }
        // priorThreads lets a re-run recognize its own earlier findings
        // instead of duplicating them.
        result.put("priorThreads", new JsonArray(context.findingsOf(scope.id()).stream()
                .map(ReviewToolCodec::findingStateToJson)
                .toList()));

        if (sectionsJson.isPresent()) {
            result.put("sections", sectionsJson.get());
            // The grouping is never truncated mid-array -- that would hand an
            // agent a lie it could act on -- so when it alone is bigger than
            // the whole budget, the overage is reported rather than hidden:
            // a caller that asked for this explicitly gets all of it, plus a
            // signal that maxBytes was not honoured, instead of a silently
            // blown budget.
            if (sectionsBytes > maxBytes) {
                result.put("sectionsOverBudget", new JsonBoolean(true));
            }
        }
        if (instructionsJson.isPresent()) {
            result.put("instructions", instructionsJson.get());
            if (instructionsBytes > maxBytes) {
                result.put("instructionsOverBudget", new JsonBoolean(true));
            }
        }
        if (impactJson.isPresent()) {
            result.put("impact", impactJson.get());
            // Absent, not empty: a failed caller search must not read as
            // "nobody calls this".
            graph.flatMap(entry -> entry.fanIn().unavailableReason())
                    .ifPresent(reason -> result.put("impactUnavailable", new JsonString(reason)));
        }
        return result;
    }

    /** Ceiling on the generated instructions; they are returned whole or refused, never cut. */
    private static final int MAX_INSTRUCTIONS_BYTES = 32 * 1024;

    private JsonValue instructionsJson(ReviewScope scope, ManagedSessionId caller) throws McpToolException {
        McpSessionContext.ReviewIntegration integration = context.reviewIntegration(scope, caller);
        if (integration.text().getBytes(StandardCharsets.UTF_8).length > MAX_INSTRUCTIONS_BYTES) {
            throw new McpToolException("The review instructions exceed " + MAX_INSTRUCTIONS_BYTES + " bytes.");
        }
        return JsonObject.empty()
                .put("version", new JsonNumber("1"))
                .put("mode", new JsonString(integration.mode()))
                .put("text", new JsonString(integration.text()));
    }

    /**
     * The scope's change graph and caller scan, or empty if the graph could
     * not be built. {@link ChangeGraph#of} (via {@link SymbolScan}) can throw
     * unchecked on a parse edge case; that must cost the optional extras
     * built on it, never the whole call -- a caller who merely opted into
     * {@code sections} or {@code impact} must still get {@code hunks},
     * {@code scope} and {@code files}.
     *
     * <p>Scanned synchronously, unlike the board's own background scan:
     * an MCP tool call already runs off the UI thread, {@link
     * OutOfDiffFanIn#scan} bounds itself with a 30s timeout, and handing an
     * agent a first-call-always-unavailable answer it will then act on is
     * worse than making it wait.</p>
     *
     * <p>Only a SUCCESSFUL build is cached -- a parse edge case must stay
     * retryable rather than being pinned as this scope's answer.</p>
     */
    private Optional<GraphCacheEntry> graphFor(ReviewScope scope, UnifiedDiff diff) {
        GraphCacheEntry cached = graphByScope.get(scope.id());
        if (cached != null && cached.diff() == diff) {
            return Optional.of(cached);
        }
        try {
            ChangeGraph graph = graphBuilder.apply(diff);
            GraphCacheEntry entry = new GraphCacheEntry(diff, graph,
                    OutOfDiffFanIn.forScope(scope, graph, diff));
            graphByScope.put(scope.id(), entry);
            return Optional.of(entry);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "review_scope: could not build the change graph for scope "
                    + scope.id() + "; omitting sections and impact: " + e.getMessage(), e);
            return Optional.empty();
        }
    }

    /**
     * {@code sections} from the scope's cached graph and scan, or empty if
     * the grouping could not be computed.
     *
     * <p>A live surface (the Review board's rail) numbers its cards off the
     * reading path's order, not {@link Sections#of}'s own grouping order --
     * see {@link ReadingPath.Path#sections()}. An agent reading {@code
     * sections} off the plain grouping would disagree with the human looking
     * at the same review over which card is ①, so this reorders the SAME
     * sections through {@link ReadingPath#of} before handing them out,
     * exactly as the rail does -- fan-in scan included, so the two agree on
     * the rank's first term as well as on the ordering.</p>
     *
     * <p>Recomputed from the cached graph per call rather than cached
     * itself: it is in-memory work over a graph already built, and the
     * expensive parts -- the parse and the grep -- are what the cache
     * holds.</p>
     */
    private Optional<JsonValue> computeSections(ReviewScope scope, UnifiedDiff diff, GraphCacheEntry entry) {
        try {
            List<Sections.Section> sections = Sections.of(diff, entry.graph());
            ReadingPath.Path path = ReadingPath.of(diff, entry.graph(), sections, entry.fanIn());
            return Optional.of(ReviewToolCodec.sectionsToJson(path.sections()));
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "review_scope: could not compute sections for scope "
                    + scope.id() + "; omitting: " + e.getMessage(), e);
            return Optional.empty();
        }
    }

    /**
     * The comma-separated {@code include} argument's tokens, stripped. An
     * unknown token, or a missing/blank argument, simply names nothing --
     * this is an optional read, and a typo must not fail the call.
     */
    private static Set<String> includes(JsonObject args) throws McpToolException {
        return optionalStringArg(args, "include")
                .map(value -> Stream.of(value.split(","))
                        .map(String::strip)
                        .filter(token -> !token.isEmpty())
                        .collect(Collectors.toUnmodifiableSet()))
                .orElse(Set.of());
    }

    private JsonValue reviewFinding(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        ReviewScope scope = requireScope(caller, args);

        if (!(arrayArgument(args, "findings") instanceof JsonArray array)) {
            throw new McpToolException("findings must be an array");
        }
        String author = context.reviewerName(caller);
        List<ReviewAnnotation> decoded = new ArrayList<>();
        for (JsonValue element : array.elements()) {
            if (!(element instanceof JsonObject obj)) {
                throw new McpToolException("each finding must be an object");
            }
            String id = ReviewToolCodec.requireString(obj, "id");
            Optional<ReviewAnnotation> existing = context.findingsOf(scope.id()).stream()
                    .filter(finding -> finding.id().equals(id))
                    .findFirst();
            decoded.add(ReviewToolCodec.findingFromJson(scope.id(), obj, ReviewToolCodec.findingAuthor(obj, author),
                    existing));
        }
        rejectMisplacedWithheldFindings(scope, decoded);
        // Decoded in full before anything is stored: a batch with one bad
        // entry writes nothing, rather than half a review.
        context.upsertFindings(decoded);
        return JsonObject.empty()
                .put("scopeId", new JsonString(scope.id()))
                .put("findings", JsonNumber.of(decoded.size()));
    }

    /**
     * Once a tour exists, a finding withheld behind one of its checks must
     * sit on that check's step -- the same rule {@code review_tour} applies
     * to findings already stored when a tour arrives.
     */
    private void rejectMisplacedWithheldFindings(ReviewScope scope, List<ReviewAnnotation> decoded)
            throws McpToolException {
        Optional<TourRecord> tour = context.tourOf(scope.id());
        if (tour.isEmpty() || decoded.stream().allMatch(finding -> finding.withheldBy().isEmpty())) {
            return;
        }
        List<String> errors = TourValidator.withheldFindingErrors(tour.get().tour(),
                AnchorIndex.of(context.reviewDiff(scope)), decoded);
        if (!errors.isEmpty()) {
            throw new McpToolException("review_finding rejected, nothing stored:\n- " + String.join("\n- ", errors));
        }
    }

    /**
     * {@code review_recheck}: the agent's answer to the one question neither
     * a hunk digest nor {@link app.drydock.review.BaseMove}'s intersection
     * can reach (spec §9.7).
     *
     * <p>The relevance filter is file-level and lexical and names its own
     * blind spot: a base change that alters behaviour without touching a file
     * this scope references is invisible to it. An agent has no such
     * boundary, so it can close that gap -- but only in one direction.
     * {@code affected == true} adds staleness, which costs at worst a wasted
     * re-read. {@code affected == false} is advice and clears nothing,
     * because an agent wrong THAT way would leave a human's approval standing
     * over code nobody re-read. Nothing in this method or below it touches a
     * verdict, which is what makes that true by construction rather than by
     * every reader remembering it.</p>
     *
     * <p>Which base move is being assessed is drydock's to say, not the
     * agent's: {@code fromBase} comes from each hunk's own verdict and {@code
     * toBase} from the scope's current base, so the key written here is the
     * key the board reads with. See {@link
     * ReviewToolCodec#assessmentsFromJson}, which also owns the hunkId ->
     * digest translation and the three refusals.</p>
     */
    private JsonValue reviewRecheck(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        ReviewScope scope = requireScope(caller, args);

        String toBase = context.currentReviewBase(scope).orElseThrow(() -> new McpToolException(
                "The base of scope '" + scope.id() + "' does not resolve to a commit right now, so "
                        + "there is no base move to assess. Nothing was recorded."));
        Map<String, ReviewVerdict> verdictsByDigest = new LinkedHashMap<>();
        for (ReviewVerdict verdict : context.verdictsOf(scope.id())) {
            verdictsByDigest.put(verdict.hunkDigest(), verdict);
        }
        List<RecheckAssessment> decoded = ReviewToolCodec.assessmentsFromJson(scope.id(),
                arrayArgument(args, "assessments"), context.reviewDiff(scope), verdictsByDigest, toBase,
                Instant.now());
        // Decoded in full before anything is stored, like review_finding: a
        // batch with one bad entry writes nothing rather than half a recheck.
        context.putAssessments(decoded);
        return JsonObject.empty()
                .put("scopeId", new JsonString(scope.id()))
                .put("assessments", JsonNumber.of(decoded.size()))
                // Echoed because it is the only half with an effect: an agent
                // that sent ten and marked none has changed nothing, and
                // saying so is cheaper than letting it believe otherwise.
                .put("markedStale", JsonNumber.of(
                        (int) decoded.stream().filter(RecheckAssessment::affected).count()));
    }

    /**
     * {@code review_answer}: appends the agent's reply to a thread. The
     * {@code propose*} fields are suggestions -- they are recorded in the
     * thread text and never applied, because the store changes when the human
     * accepts, not when the agent asks (schema §4).
     */
    private JsonValue reviewAnswer(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        ReviewScope scope = requireScope(caller, args);
        String findingId = requiredStringArg(args, "findingId");
        String body = PromptSafety.checkInboundText(requiredStringArg(args, "body"), "body");

        Optional<Severity> proposeSeverity = optionalStringArg(args, "proposeSeverity")
                .flatMap(Severity::fromWire);
        boolean proposeResolve = optionalBooleanArg(args, "proposeResolve", false);
        StringBuilder text = new StringBuilder(body);
        proposeSeverity.ifPresent(severity ->
                text.append("\n\n[proposes severity: ").append(severity.wireName()).append("]"));
        if (proposeResolve) {
            text.append("\n\n[proposes resolving this finding]");
        }

        String author = context.reviewerName(caller);
        ReviewAnnotation.Key key = new ReviewAnnotation.Key(scope.id(), findingId);
        ReviewAnnotation updated = context.mutateAnnotation(key, current ->
                        current.withReply(new ReviewAnnotation.Message(author, Instant.now(),
                                text.toString())))
                .orElseThrow(() -> new McpToolException("No finding '" + findingId
                        + "' in scope '" + scope.id() + "'."));
        return JsonObject.empty()
                .put("id", new JsonString(updated.id()))
                .put("scopeId", new JsonString(updated.scopeId()))
                .put("messages", JsonNumber.of(updated.thread().size()));
    }

    /**
     * {@code review_ask_answer}: closes a peek question and hands the
     * answer to the board that asked it. Unknown, foreign and already-
     * answered ids are one message, the same indistinguishability as
     * {@code reviewScope} -- an agent must learn nothing from a refusal.
     */
    private JsonValue reviewAskAnswer(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        String questionId = requiredStringArg(args, "questionId");
        String answer = PromptSafety.checkInboundText(requiredStringArg(args, "answer"), "answer");

        PendingQuestions.AnsweredAsk answered = context.answerAsk(questionId, caller, answer)
                .orElseThrow(() -> new McpToolException("No pending question '" + questionId
                        + "' for this session."));
        return JsonObject.empty()
                .put("questionId", new JsonString(questionId))
                .put("symbol", new JsonString(answered.ask().symbol()))
                .put("scopeId", new JsonString(answered.ask().scopeId()));
    }

    /**
     * What the human has settled on a scope: its findings, whether the review
     * was submitted and, when a tour exists, the tour's progress.
     *
     * <p>Findings and submission status need no diff, so a scope whose diff
     * cannot be produced (a PR with no local checkout, or a git failure)
     * still reports them. The {@code tour} key is omitted in that case rather
     * than emitted empty: an absent key says "cannot be known right now", an
     * empty one would claim nothing is settled (the same absent-vs-zero rule
     * the sidebar's {@code ◨n} badge follows).</p>
     */
    private JsonValue reviewState(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        ReviewScope scope = requireScope(caller, args);

        JsonObject result = JsonObject.empty();
        result.put("findings", new JsonArray(context.findingsOf(scope.id()).stream()
                        .map(ReviewToolCodec::findingStateToJson)
                        .toList()))
                .put("submitted", new JsonBoolean(context.reviewSubmitted(scope.id())));
        Optional<TourRecord> tour = context.tourOf(scope.id());
        if (tour.isPresent()) {
            try {
                String current = TourFingerprint.of(context.reviewDiff(scope));
                result.put("tour", TourStateJson.of(tour.get(), current));
            } catch (McpToolException e) {
                LOG.log(Level.WARNING, "review_state: could not diff scope " + scope.id() + " for its tour", e);
            }
        }
        return result;
    }

    // ---- review_tour ---------------------------------------------------

    private JsonValue reviewTour(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        ReviewScope scope = requireScope(caller, args);
        UnifiedDiff diff = context.reviewDiff(scope);
        List<TourStep> steps;
        try {
            steps = TourCodec.stepsFromAgent(arrayArgument(args, "steps"));
        } catch (TourCodec.InvalidTour e) {
            // Every fault at once, one per line -- the same shape the
            // validation rejections below report -- so one resubmission can
            // fix all of them instead of one field at a time.
            throw new McpToolException("review_tour rejected, nothing stored:\n- "
                    + String.join("\n- ", e.problems()));
        }
        checkTourText(steps);
        Optional<String> intent = intentArgument(args);
        Optional<ReviewTour.Kind> kind = kindArgument(args);
        boolean onlySteps = optionalBooleanArg(args, "onlySteps", false);
        List<ReviewAnnotation> findings = context.findingsOf(scope.id());
        List<HunkTake> takes = takesArgument(args, diff, findings);
        // Read before the store write: it touches the checkout, and the
        // transform runs under the store's lock.
        List<String> noteErrors = impactNoteErrors(caller, steps);
        TourRecord stored;
        try {
            if (onlySteps) {
                String missing = "review_tour rejected, nothing stored: onlySteps needs a stored tour, and scope "
                        + scope.id() + " has no tour; post the whole tour without onlySteps";
                if (context.tourOf(scope.id()).isEmpty()) {
                    throw new McpToolException(missing);
                }
                stored = context.updateTour(scope.id(), current -> {
                    // Replaced steps join the stored tour, so they take its kind.
                    ReviewTour.Kind storedKind = current.tour().kind();
                    if (kind.isPresent() && kind.get() != storedKind) {
                        throw new TourRejected(List.of("onlySteps keeps the stored tour's kind, \""
                                + storedKind.wireName() + "\"; post the whole tour to change it"));
                    }
                    // Judged on the record as it is when written: the
                    // reviewer may have overridden a stale step meanwhile.
                    List<String> live = TourMerge.notStaleReplacements(current, steps, diff);
                    if (!live.isEmpty()) {
                        throw new TourRejected(live);
                    }
                    TourRecord merged = TourMerge.replaceSteps(current, steps, diff);
                    // The stored intent stays unless a new one is sent.
                    if (intent.isPresent()) {
                        merged = merged.withTour(merged.tour().withIntent(intent));
                    }
                    return validated(withTakes(merged, current, takes, diff), diff, findings, noteErrors);
                })
                        .orElseThrow(() -> new McpToolException(missing));
            } else {
                TourRecord fresh = TourRecord.fresh(
                        new ReviewTour(scope.id(), TourFingerprint.of(diff), steps, intent, takes,
                                kind.orElse(ReviewTour.Kind.TOUR)), diff);
                Optional<TourRecord> replaced = context.updateTour(scope.id(), current ->
                        validated(withTakes(repost(fresh, current), current, takes, diff), diff, findings, noteErrors));
                if (replaced.isPresent()) {
                    stored = replaced.get();
                } else {
                    stored = validated(fresh, diff, findings, noteErrors);
                    context.putTour(stored);
                }
            }
        } catch (TourRejected e) {
            throw new McpToolException("review_tour rejected, nothing stored:\n- " + String.join("\n- ", e.errors));
        }
        List<TourStep> storedSteps = stored.tour().steps();
        int checks = storedSteps.stream().mapToInt(step -> step.checks().size()).sum();
        JsonObject result = JsonObject.empty()
                .put("scopeId", new JsonString(scope.id()))
                .put("kind", new JsonString(stored.tour().kind().wireName()))
                .put("steps", JsonNumber.of(storedSteps.size()))
                .put("checks", JsonNumber.of(checks));
        if (onlySteps) {
            result.put("staleRemaining", JsonArray.of(storedSteps.stream()
                    .filter(step -> stored.progress(step.id()).stale())
                    .<JsonValue>map(step -> new JsonString(step.id()))
                    .toList()));
        }
        return result;
    }

    /** A tour store transform's way of refusing: carries every error, and nothing is stored. */
    private static final class TourRejected extends RuntimeException {
        private final List<String> errors;

        TourRejected(List<String> errors) {
            super(String.join("; ", errors), null, false, false);
            this.errors = List.copyOf(errors);
        }
    }

    /** {@code record} if its tour passes full validation; otherwise throws {@link TourRejected}. */
    private static TourRecord validated(TourRecord record, UnifiedDiff diff, List<ReviewAnnotation> findings,
                                        List<String> noteErrors) {
        List<String> errors = new ArrayList<>(TourValidator.validate(record.tour(), diff, findings));
        errors.addAll(noteErrors);
        if (!errors.isEmpty()) {
            throw new TourRejected(errors);
        }
        return record;
    }

    /**
     * A whole new tour over {@code previous}: the hunk diff's own decisions
     * survive, and so does whether the hunk diff's pre-tour verdicts were
     * already seeded -- once seeded, the verdicts stored are the previous
     * tour's derivations, which must not be seeded as if a human had set them.
     */
    private static TourRecord repost(TourRecord fresh, TourRecord previous) {
        TourRecord record = fresh;
        for (Map.Entry<String, HunkOverride> override : previous.hunkOverrides().entrySet()) {
            record = record.withHunkOverride(override.getKey(), Optional.of(override.getValue()));
        }
        return record.withSeeded(previous.seeded());
    }

    // ---- review_check --------------------------------------------------

    private JsonValue reviewCheck(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        ReviewScope scope = requireScope(caller, args);
        String checkId = requiredStringArg(args, "checkId");
        String rawVerdict = requiredStringArg(args, "verdict");
        StepGrading.RiskVerdict verdict = StepGrading.RiskVerdict.fromWire(rawVerdict).orElseThrow(() ->
                new McpToolException("verdict must be holds, partly or doesNotHold; got " + rawVerdict));
        String reason = PromptSafety.checkInboundText(requiredStringArg(args, "reason"), "review_check.reason");
        TourRecord record = context.tourOf(scope.id())
                .orElseThrow(() -> new McpToolException("scope " + scope.id() + " has no tour"));
        TourStep step = record.tour().stepOfCheck(checkId)
                .orElseThrow(() -> new McpToolException("no check " + checkId + " in the tour"));
        TourCheck check = step.check(checkId).orElseThrow();
        CheckProgress progress = record.progress(step.id()).check(check.id());
        if (progress.status() != CheckProgress.Status.AWAITING_AGENT) {
            throw new McpToolException("check " + checkId + " is not awaiting a verdict (it is "
                    + progress.status() + ")");
        }
        String current = TourFingerprint.of(context.reviewDiff(scope));
        if (!current.equals(record.tour().diffFingerprint())) {
            return JsonObject.empty()
                    .put("scopeId", new JsonString(scope.id()))
                    .put("checkId", new JsonString(checkId))
                    .put("dropped", new JsonBoolean(true))
                    .put("reason", new JsonString("the diff changed since this answer was given; verdict dropped"));
        }
        CheckProgress[] applied = new CheckProgress[1];
        try {
            context.updateTour(scope.id(), latest -> {
                // Re-checked on the record as it is now: the reviewer may
                // have retried or reset the check since the read above.
                TourStep owner = latest.tour().stepOfCheck(checkId)
                        .orElseThrow(() -> new TourRejected(List.of("no check " + checkId + " in the tour")));
                TourCheck ownCheck = owner.check(checkId).orElseThrow();
                CheckProgress now = latest.progress(owner.id()).check(ownCheck.id());
                if (now.status() != CheckProgress.Status.AWAITING_AGENT) {
                    throw new TourRejected(List.of("check " + checkId + " is not awaiting a verdict (it is "
                            + now.status() + ")"));
                }
                applied[0] = StepGrading.applyRiskVerdict(ownCheck, now, verdict, reason);
                return latest.withProgress(latest.progress(owner.id()).withCheck(applied[0]));
            }).orElseThrow(() -> new McpToolException("scope " + scope.id() + " has no tour"));
        } catch (TourRejected e) {
            throw new McpToolException(String.join("; ", e.errors));
        }
        CheckProgress next = applied[0];
        return JsonObject.empty()
                .put("scopeId", new JsonString(scope.id()))
                .put("checkId", new JsonString(checkId))
                .put("status", new JsonString(next.status().name()));
    }

    static final int MAX_TAKE_DOES = 400;
    static final int MAX_TAKE_NOTE = 300;
    static final int MAX_RED_FLAGS = 5;
    static final int MAX_RED_FLAG = 300;

    /**
     * {@code review_tour}'s optional {@code takes}, each resolved from its
     * hunk id to the hunk's digest in {@code diff}. Every problem at once,
     * like the steps' decode: an unknown or repeated hunk id, an unknown
     * alignment, a blank or over-long text, too many red flags, or a red
     * flag naming a finding the scope does not have.
     */
    private static List<HunkTake> takesArgument(JsonObject args, UnifiedDiff diff, List<ReviewAnnotation> findings)
            throws McpToolException {
        if (!args.has("takes")) {
            return List.of();
        }
        if (!(arrayArgument(args, "takes") instanceof JsonArray array)) {
            throw new McpToolException("review_tour rejected, nothing stored:\n- takes must be an array");
        }
        Set<String> findingIds = findings.stream().map(ReviewAnnotation::id).collect(Collectors.toSet());
        Instant now = Instant.now();
        List<String> problems = new ArrayList<>();
        List<HunkTake> takes = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < array.elements().size(); i++) {
            String at = "takes[" + i + "]";
            if (!(array.elements().get(i) instanceof JsonObject take)) {
                problems.add(at + ": expected an object");
                continue;
            }
            String hunkId = take.get("hunkId") instanceof JsonString id ? id.value() : "";
            Optional<String> digest = digestOf(diff, hunkId);
            if (digest.isEmpty()) {
                problems.add(at + ".hunkId: " + (hunkId.isEmpty() ? "missing" : hunkId + " is not a hunk of the "
                        + "review diff"));
            } else if (!seen.add(hunkId)) {
                problems.add(at + ".hunkId: " + hunkId + " has a take already; send one take per hunk");
            }
            String does = take.get("does") instanceof JsonString text ? text.value().strip() : "";
            if (does.isEmpty() || does.length() > MAX_TAKE_DOES) {
                problems.add(at + ".does: what the hunk does, 1 to " + MAX_TAKE_DOES + " characters");
            }
            Optional<HunkTake.Alignment> alignment = take.get("alignment") instanceof JsonString text
                    ? HunkTake.Alignment.fromWire(text.value())
                    : Optional.empty();
            if (alignment.isEmpty()) {
                problems.add(at + ".alignment: one of aligned, partial, diverges, context");
            }
            String note = take.get("alignmentNote") instanceof JsonString text ? text.value().strip() : "";
            if (note.length() > MAX_TAKE_NOTE) {
                problems.add(at + ".alignmentNote: at most " + MAX_TAKE_NOTE + " characters");
            }
            List<HunkTake.RedFlag> flags = new ArrayList<>();
            List<JsonValue> flagValues = take.get("redFlags") instanceof JsonArray flagArray
                    ? flagArray.elements() : List.of();
            if (flagValues.size() > MAX_RED_FLAGS) {
                problems.add(at + ".redFlags: at most " + MAX_RED_FLAGS);
            }
            for (int j = 0; j < flagValues.size(); j++) {
                String flagAt = at + ".redFlags[" + j + "]";
                JsonObject flag = flagValues.get(j) instanceof JsonObject obj ? obj : JsonObject.empty();
                String text = flag.get("text") instanceof JsonString value ? value.value().strip() : "";
                if (text.isEmpty() || text.length() > MAX_RED_FLAG) {
                    problems.add(flagAt + ".text: 1 to " + MAX_RED_FLAG + " characters");
                }
                Optional<String> findingId = flag.get("findingId") instanceof JsonString value
                        ? Optional.of(value.value().strip()).filter(id -> !id.isEmpty())
                        : Optional.empty();
                if (findingId.isPresent() && !findingIds.contains(findingId.get())) {
                    problems.add(flagAt + ".findingId: " + findingId.get() + " is not a finding of this scope; "
                            + "post it with review_finding first");
                }
                flags.add(new HunkTake.RedFlag(text, findingId));
            }
            if (problems.isEmpty()) {
                takes.add(new HunkTake(digest.get(), does, alignment.get(), note, flags, now));
            }
        }
        if (!problems.isEmpty()) {
            throw new McpToolException("review_tour rejected, nothing stored:\n- " + String.join("\n- ", problems));
        }
        for (HunkTake take : takes) {
            PromptSafety.checkInboundText(take.does(), "tour.take.does");
            PromptSafety.checkInboundText(take.alignmentNote(), "tour.take.alignmentNote");
            for (HunkTake.RedFlag flag : take.redFlags()) {
                PromptSafety.checkInboundText(flag.text(), "tour.take.redFlag");
            }
        }
        return takes;
    }

    /** The digest of the hunk {@code hunkId} names in {@code diff}, if it names one. */
    private static Optional<String> digestOf(UnifiedDiff diff, String hunkId) {
        return HunkIds.parseHunkId(hunkId).flatMap(anchor -> diff.files().stream()
                .filter(file -> file.path().equals(anchor.file()))
                .filter(file -> anchor.hunkIndex() >= 0 && anchor.hunkIndex() < file.hunks().size())
                .findFirst()
                .map(file -> HunkDigest.of(file.path(), file.hunks().get(anchor.hunkIndex()))));
    }

    /**
     * {@code record} with the takes merged: a sent take replaces the stored
     * take of the same hunk, and the stored takes of the other hunks still in
     * {@code diff} stay ({@code previous} is the record before this post, if
     * any).
     */
    private static TourRecord withTakes(TourRecord record, TourRecord previous, List<HunkTake> sent,
                                        UnifiedDiff diff) {
        Set<String> live = TourRecord.rowsOf(diff).keySet();
        Map<String, HunkTake> merged = new LinkedHashMap<>();
        if (previous != null) {
            for (HunkTake take : previous.tour().takes()) {
                if (live.contains(take.hunkDigest())) {
                    merged.put(take.hunkDigest(), take);
                }
            }
        }
        for (HunkTake take : sent) {
            merged.put(take.hunkDigest(), take);
        }
        return record.withTour(record.tour().withTakes(List.copyOf(merged.values())));
    }

    /** The most characters a tour's intent may have. */
    static final int MAX_TOUR_INTENT = 1000;

    /** {@code review_tour}'s optional {@code intent}: stripped, blank as absent, checked like the tour's text. */
    private static Optional<String> intentArgument(JsonObject args) throws McpToolException {
        Optional<String> intent = optionalStringArg(args, "intent").map(String::strip).filter(text -> !text.isEmpty());
        if (intent.isPresent()) {
            if (intent.get().length() > MAX_TOUR_INTENT) {
                throw new McpToolException("review_tour rejected, nothing stored:\n- intent is longer than "
                        + MAX_TOUR_INTENT + " characters");
            }
            PromptSafety.checkInboundText(intent.get(), "tour.intent");
        }
        return intent;
    }

    /** review_tour's {@code kind}: empty when absent; an unknown name is refused. */
    private static Optional<ReviewTour.Kind> kindArgument(JsonObject args) throws McpToolException {
        Optional<String> name = optionalStringArg(args, "kind");
        if (name.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(ReviewTour.Kind.ofWireName(name.get()).orElseThrow(() -> new McpToolException(
                "review_tour rejected, nothing stored:\n- kind must be \"tour\" or \"sections\"; got "
                        + name.get())));
    }

    private static void checkTourText(List<TourStep> steps) throws McpToolException {
        for (TourStep step : steps) {
            PromptSafety.checkInboundText(step.title(), "tour.step.title");
            PromptSafety.checkInboundText(step.narrative(), "tour.step.narrative");
            for (TourAnchor anchor : step.anchors()) {
                PromptSafety.checkInboundText(anchor.note(), "tour.anchor.note");
            }
            for (ImpactNote note : step.impactNotes()) {
                PromptSafety.checkInboundText(note.text(), "tour.impactNote.text");
            }
            for (TourCheck check : step.checks()) {
                for (int attempt = 0; attempt < check.versions(); attempt++) {
                    TourCheck version = check.version(attempt);
                    PromptSafety.checkInboundText(version.prompt(), "tour.check.prompt");
                    PromptSafety.checkInboundText(version.explanation(), "tour.check.explanation");
                    for (TourCheck.Choice choice : version.choices()) {
                        PromptSafety.checkInboundText(choice.text(), "tour.check.choice");
                    }
                }
            }
        }
    }

    /** A claimed impact note must point at a line that exists in the checkout. */
    private List<String> impactNoteErrors(ManagedSessionId caller, List<TourStep> steps) {
        List<String> errors = new ArrayList<>();
        for (TourStep step : steps) {
            for (ImpactNote note : step.impactNotes()) {
                if (note.line() >= 1 && context.excerpt(caller, note.file(), note.line(), 0).isEmpty()) {
                    errors.add("step " + step.id() + ": impact note points at " + note.file() + ":" + note.line()
                            + ", which does not exist in the checkout");
                }
            }
        }
        return errors;
    }

    // ---- review_comments -----------------------------------------------

    private JsonValue reviewComments(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);

        Optional<String> scopeFilter = optionalStringArg(args, "scopeId");

        JsonArray comments = new JsonArray(context.annotations(caller).stream()
                .filter(annotation -> annotation.status() == AnnotationStatus.OPEN
                        || annotation.status() == AnnotationStatus.SENT)
                .filter(annotation -> scopeFilter.isEmpty() || annotation.scopeId().equals(scopeFilter.get()))
                .map(annotation -> toComment(caller, annotation))
                .flatMap(Optional::stream)
                .toList());

        return JsonObject.empty()
                .put("base_branch", optionalString(context.baseBranch(caller)))
                .put("comments", comments);
    }

    private Optional<JsonValue> toComment(ManagedSessionId caller, ReviewAnnotation annotation) {
        if (annotation.wholePr()) {
            // About the change as a whole: no line to decode and no excerpt, but the agent's next
            // round must still see it and its thread.
            return Optional.of(JsonObject.empty()
                    .put("id", new JsonString(annotation.id()))
                    .put("file", new JsonString(""))
                    .put("line", JsonNull.INSTANCE)
                    .put("whole_change", new JsonBoolean(true))
                    .put("status", new JsonString(annotation.status().name()))
                    .put("scopeId", new JsonString(annotation.scopeId()))
                    .put("severity", new JsonString(annotation.effectiveSeverity().wireName()))
                    .put("excerpt", JsonNull.INSTANCE)
                    .put("hint", JsonNull.INSTANCE)
                    .put("thread", threadJson(annotation)));
        }
        LineRef ref;
        try {
            ref = AnnotationLines.decode(annotation.startKey());
        } catch (IllegalArgumentException e) {
            LOG.log(Level.WARNING, "Skipping annotation " + annotation.id()
                    + " with undecodable line key '" + annotation.startKey() + "'", e);
            return Optional.empty();
        }

        JsonValue excerpt;
        JsonValue hint;
        if (ref.deleted()) {
            excerpt = JsonNull.INSTANCE;
            hint = new JsonString("This line was deleted; it is not in the working tree. See it with: "
                    + "git show " + context.baseBranch(caller).orElse("<base_branch>") + ":" + annotation.file());
        } else {
            excerpt = optionalString(context.excerpt(caller, annotation.file(), ref.line(), 2));
            hint = JsonNull.INSTANCE;
        }

        JsonArray thread = threadJson(annotation);

        return Optional.of(JsonObject.empty()
                .put("id", new JsonString(annotation.id()))
                .put("file", new JsonString(annotation.file()))
                .put("line", JsonNumber.of(ref.line()))
                .put("deleted_line", new JsonBoolean(ref.deleted()))
                .put("status", new JsonString(annotation.status().name()))
                .put("scopeId", new JsonString(annotation.scopeId()))
                .put("severity", new JsonString(annotation.effectiveSeverity().wireName()))
                .put("excerpt", excerpt)
                .put("hint", hint)
                .put("thread", thread));
    }

    private static JsonArray threadJson(ReviewAnnotation annotation) {
        return new JsonArray(annotation.thread().stream()
                .map(message -> (JsonValue) JsonObject.empty()
                        .put("author", new JsonString(message.author()))
                        .put("at", new JsonString(message.at().toString()))
                        .put("text", new JsonString(message.text())))
                .toList());
    }

    // ---- review_reply ---------------------------------------------------

    private JsonValue reviewReply(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        String id = requiredStringArg(args, "id");
        String note = requiredStringArg(args, "note");
        boolean addressed = optionalBooleanArg(args, "addressed", false);
        Optional<String> scopeId = optionalStringArg(args, "scopeId");

        // Resolves WHICH finding, not its current value. Finding ids are
        // agent-chosen and repeat across scopes, so an id alone can name two
        // different findings; that ambiguity is refused rather than guessed,
        // because guessing is precisely the bug (scoped) keying exists to
        // prevent. The store's own keyed lookup below decides on current
        // values.
        ReviewAnnotation.Key key = resolveFindingKey(caller, id, scopeId);

        ReviewAnnotation.Message reply = new ReviewAnnotation.Message("Claude", Instant.now(), note);
        Optional<ReviewAnnotation> result;
        try {
            result = context.mutateAnnotation(key, current -> {
                // Checked INSIDE the transform, against the stored value: the
                // human may have clicked Resolve between the ownership read
                // above and this write, and a refusal decided outside would
                // then overwrite their final verdict (and any note they added
                // with it).
                if (current.status() == AnnotationStatus.RESOLVED
                        || current.status() == AnnotationStatus.FIXED) {
                    throw new Refusal(new McpToolException("Annotation '" + id + "' is already "
                            + current.status() + "; the human's verdict is final."));
                }
                ReviewAnnotation replied = current.withReply(reply);
                return addressed ? replied.withStatus(AnnotationStatus.ADDRESSED) : replied;
            });
        } catch (Refusal refusal) {
            throw refusal.toolException();
        }

        ReviewAnnotation updated = result.orElseThrow(() ->
                new McpToolException("No such finding '" + id + "'."));
        return JsonObject.empty()
                .put("id", new JsonString(updated.id()))
                .put("scopeId", new JsonString(updated.scopeId()))
                .put("status", new JsonString(updated.status().name()));
    }

    /**
     * Finds the one finding {@code id} names among the caller's addressable
     * scopes. An id present in two scopes is ambiguous and is refused with
     * the candidates listed, so the agent re-calls with {@code scopeId}
     * rather than having drydock pick one.
     */
    private ReviewAnnotation.Key resolveFindingKey(ManagedSessionId caller, String id,
                                                   Optional<String> scopeId) throws McpToolException {
        List<ReviewAnnotation> matches = context.annotations(caller).stream()
                .filter(candidate -> candidate.id().equals(id))
                .filter(candidate -> scopeId.isEmpty() || candidate.scopeId().equals(scopeId.get()))
                .toList();
        if (matches.isEmpty()) {
            throw new McpToolException("No such finding '" + id + "'"
                    + scopeId.map(scope -> " in scope '" + scope + "'").orElse("") + ".");
        }
        if (matches.size() > 1) {
            throw new McpToolException("Finding '" + id + "' exists in more than one review scope ("
                    + matches.stream().map(ReviewAnnotation::scopeId).distinct().sorted()
                            .collect(java.util.stream.Collectors.joining(", "))
                    + "); pass scopeId to say which.");
        }
        return matches.get(0).key();
    }

    /**
     * Carries an {@link McpToolException} out of an annotation transform, which
     * cannot declare a checked exception. Never escapes {@link #reviewReply},
     * which unwraps it immediately -- the alternative was widening the store's
     * transform type just so one caller could refuse.
     */
    private static final class Refusal extends RuntimeException {

        private final McpToolException toolException;

        Refusal(McpToolException toolException) {
            super(toolException.getMessage(), toolException);
            this.toolException = toolException;
        }

        McpToolException toolException() {
            return toolException;
        }
    }

    // ---- worktree_create --------------------------------------------------

    private JsonValue worktreeCreate(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);

        if (!registry.maySpawn(caller)) {
            throw new McpToolException("This session was started by an agent and may not create worktrees or "
                    + "sessions; the human can do this from the UI.");
        }

        JsonObject args = asObject(arguments);
        McpSessionContext.RepoHandle target = resolveTarget(caller, args);
        if (target.remote()) {
            throw new McpToolException("Repository '" + target.name() + "' is remote; Drydock cannot create "
                    + "worktrees in it.");
        }
        String branch = requiredStringArg(args, "branch");
        Optional<String> startPoint = optionalStringArg(args, "start_point");
        boolean existing = strictBooleanArg(args, "existing", false);

        if (existing && startPoint.isPresent()) {
            // Before the charge, so nothing is spent and nothing refunded.
            throw new McpToolException("start_point cannot be combined with existing: true; an existing "
                    + "branch already has its history.");
        }
        if (!existing) {
            // Deliberately not applied with existing: the refname rules vet a
            // name being minted, and the shadow rule would reject
            // origin/feat/x, which is a legitimate way to name a branch that
            // exists. What guards that path is the catalog -- only refs git
            // itself listed reach git -- plus a check on the derived local
            // name, which these rules would never see.
            BranchNames.validate(branch, context.remoteNames(target));
        }

        try {
            registry.chargeWorktree(caller);
        } catch (McpBudgetExhaustedException e) {
            throw new McpToolException(e.getMessage());
        }

        try {
            if (existing) {
                McpSessionContext.ExistingBranchWorktree adopted =
                        context.createWorktreeOnExistingBranch(target, branch);
                return JsonObject.empty()
                        .put("path", new JsonString(adopted.path().toString()))
                        // The RESOLVED local name, unlike the create path's
                        // echo of the argument: adopting origin/feat/x opens
                        // feat/x, and that is the name session_start needs.
                        .put("branch", new JsonString(adopted.branch()))
                        .put("tracking", optionalString(adopted.tracking()));
            }
            Path path = context.createWorktree(target, branch, startPoint);
            return JsonObject.empty()
                    .put("path", new JsonString(path.toString()))
                    .put("branch", new JsonString(branch));
        } catch (McpWorktreeMayExistException e) {
            // No refund: the add may already have created the worktree, and a
            // refunded retry would hit "already exists" with nothing spent and
            // nothing said. Java enforces this arm coming first.
            throw e;
        } catch (McpToolException e) {
            registry.refundWorktree(caller);
            throw e;
        }
    }

    // ---- session_start ------------------------------------------------------

    private JsonValue sessionStart(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);

        if (!registry.maySpawn(caller)) {
            throw new McpToolException("This session was started by an agent and may not create worktrees or "
                    + "sessions; the human can do this from the UI.");
        }

        JsonObject args = asObject(arguments);
        McpSessionContext.RepoHandle target = resolveTarget(caller, args);
        String rawPath = requiredStringArg(args, "worktree_path");
        Optional<String> prompt = optionalStringArg(args, "prompt");
        if (prompt.isPresent()) {
            PromptSafety.validate(prompt.get());
        }
        if (target.remote()) {
            throw new McpToolException("Repository '" + target.name() + "' is remote; its worktrees live on "
                    + "the remote host and Drydock cannot open sessions in them.");
        }

        Path resolved;
        try {
            resolved = Path.of(rawPath).toAbsolutePath().toRealPath();
        } catch (IOException | InvalidPathException e) {
            // InvalidPathException too: a path argument with a NUL byte (or
            // anything else the platform cannot parse) is a bad argument the
            // agent can fix, not an internal error for the -32603 catch-all.
            throw new McpToolException("Worktree path '" + rawPath + "' does not exist.");
        }

        List<Path> worktrees = context.realWorktreesOf(target);
        if (!worktrees.contains(resolved)) {
            throw new McpToolException(notAWorktreeMessage(target, resolved));
        }

        try {
            registry.chargeSession(caller);
        } catch (McpBudgetExhaustedException e) {
            throw new McpToolException(e.getMessage());
        }

        ManagedSessionId started;
        try {
            started = context.startSession(resolved, prompt);
        } catch (McpToolException e) {
            registry.refundSession(caller);
            throw e;
        }

        return JsonObject.empty()
                .put("session_id", new JsonString(started.toString()))
                .put("worktree_path", new JsonString(resolved.toString()));
    }

    /**
     * The repository a worktree or session call acts on: the caller's own
     * unless the call names another registered repository by the name {@code
     * repos_list} reports. Unknown and blank are refused, not guessed.
     *
     * <p>A name whose registered root IS the caller's own repository resolves
     * to the caller's own handle, not the catalog's registration. The two
     * handles carry different metadata, and downstream re-resolution (by
     * name and root) would otherwise give one repository two identities
     * depending on whether the caller passed {@code repo} -- most visibly
     * when a repository is renamed mid-session: the default path reads the
     * live repository, the named path would refuse the old name. Passing any
     * registered name of your own repository therefore works, and the
     * unknown-name error points at omitting {@code repo} entirely, which
     * addresses the session's own repository regardless of naming.</p>
     */
    private McpSessionContext.RepoHandle resolveTarget(ManagedSessionId caller, JsonObject args)
            throws McpToolException {
        Optional<String> repoName = optionalStringArg(args, "repo");
        if (repoName.isEmpty()) {
            return context.callerRepository(caller);
        }
        McpSessionContext.RepoHandle named = context.repositoryByName(repoName.get())
                .orElseThrow(() -> new McpToolException(
                        "No repository named '" + repoName.get() + "' is registered in Drydock; "
                                + "repos_list lists the names that can be used here. If this call targets "
                                + "your own session's repository, omit the 'repo' argument -- it is then "
                                + "addressed regardless of the name it is registered under."));
        McpSessionContext.RepoHandle own = context.callerRepository(caller);
        // Same repository under a drifted or abbreviated name: one handle, not two.
        if (realPathOrSelf(named.root()).equals(realPathOrSelf(own.root()))) {
            return own;
        }
        return named;
    }

    /**
     * The repository's own main checkout is not among {@code realWorktreesOf}
     * (see its contract), so it lands here like any other non-member. It gets
     * its own sentence because "not a worktree" is baffling for the path the
     * session is running in: what is refused is starting a second
     * {@code claude} in a tree the human is working in.
     */
    private String notAWorktreeMessage(McpSessionContext.RepoHandle target, Path resolved) {
        if (realPathOrSelf(target.root()).equals(resolved)) {
            return "'" + resolved + "' is the main checkout of '" + target.name()
                    + "', not one of its worktrees; create a worktree with worktree_create and start the "
                    + "session there.";
        }
        return "'" + resolved + "' is not a worktree of repository '" + target.name() + "'.";
    }

    private static Path realPathOrSelf(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path;
        }
    }

    // ---- session_handoff ----------------------------------------------------

    private JsonValue sessionHandoff(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        boolean workflowTarget = args.get("workflow") instanceof JsonBoolean wb && wb.value();

        // Validate before charging: a malformed brief is the agent's mistake
        // to fix, not a spend (same rule as session_rename).
        String goal = PromptSafety.checkHandoffSlot("goal", requiredStringArg(args, "goal"));
        String nextStep = PromptSafety.checkHandoffSlot("nextStep", requiredStringArg(args, "nextStep"));
        if (goal.isBlank() || nextStep.isBlank()) {
            throw new McpToolException("goal and nextStep must not be blank: a brief with no goal or no "
                    + "next step tells a successor nothing.");
        }
        Optional<String> approach = optionalSlot(args, "approach");
        Optional<String> decisions = optionalSlot(args, "decisions");
        Optional<String> ruledOut = optionalSlot(args, "ruledOut");
        Optional<String> corrections = optionalSlot(args, "corrections");

        List<String> present = new ArrayList<>(List.of(goal, nextStep));
        approach.ifPresent(present::add);
        decisions.ifPresent(present::add);
        ruledOut.ifPresent(present::add);
        corrections.ifPresent(present::add);
        PromptSafety.checkHandoffRecordSize(present);

        try {
            registry.chargeHandoff(caller);
        } catch (McpBudgetExhaustedException e) {
            throw new McpToolException(e.getMessage());
        }

        McpSessionContext.HandoffDraft draft = new McpSessionContext.HandoffDraft(
                goal, nextStep, approach, decisions, ruledOut, corrections);

        try {
            if (workflowTarget) {
                Workflow written = context.writeWorkflowHandoff(caller, draft);
                return JsonObject.empty()
                        .put("outcome", new JsonString("written"))
                        .put("target", new JsonString("workflow"))
                        .put("workflowId", new JsonString(written.id().value().toString()))
                        .put("writtenAt", new JsonString(written.brief()
                                .map(WorkflowBrief::writtenAt)
                                .map(Instant::toString)
                                .orElse("")));
            }
            HandoffBrief written = context.writeHandoff(caller, draft);
            return JsonObject.empty()
                    .put("outcome", new JsonString("written"))
                    .put("writtenAt", new JsonString(written.writtenAt().toString()));
        } catch (McpToolException | RuntimeException e) {
            // Only an outright failure is refunded -- but "outright" includes
            // an unchecked one. The context reaches git and the UI thread, and
            // a charge kept for a write that never happened would let a
            // repeatable infrastructure failure burn the whole budget.
            registry.refundHandoff(caller);
            throw e;
        }
    }

    /**
     * An optional slot. Absent OR blank means "clear this slot", never "keep
     * what was there": the tool replaces the whole brief, so a blank string
     * and a missing key have to mean the same thing.
     */
    private static Optional<String> optionalSlot(JsonObject args, String key) throws McpToolException {
        JsonValue value = args.get(key);
        if (value == null || value instanceof JsonNull) {
            return Optional.empty();
        }
        // A present non-string is refused rather than read as "clear this
        // slot": the tool replaces the whole brief, so silently dropping a
        // ruledOut sent as an array would answer "written" for a brief that
        // lost it.
        if (!(value instanceof JsonString text)) {
            throw new McpToolException(key + " must be a string.");
        }
        if (text.value().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(PromptSafety.checkHandoffSlot(key, text.value()));
    }

    // ---- session_rename -----------------------------------------------------

    private JsonValue sessionRename(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        // Validate before charging: a malformed title is the agent's mistake
        // to fix, not a spend.
        String title = PromptSafety.checkSessionTitle(requiredStringArg(args, "title"));

        try {
            registry.chargeRename(caller);
        } catch (McpBudgetExhaustedException e) {
            throw new McpToolException(e.getMessage());
        }

        RenameOutcome outcome;
        try {
            outcome = context.renameSession(caller, title);
        } catch (McpToolException e) {
            // Only an outright failure is refunded. The refused OUTCOMES are
            // charged: each one still costs an UI hop and a turn under the
            // state lock, dispatched from an unbounded virtual-thread
            // executor, and each one says what is wrong, so twenty attempts
            // is far more than an agent needs to stop.
            registry.refundRename(caller);
            throw e;
        }

        return switch (outcome.kind()) {
            case RENAMED -> renameResult("renamed", outcome.currentName());
            case UNCHANGED -> renameResult("unchanged", outcome.currentName());
            case PINNED -> throw new McpToolException("This session was named by the human ('"
                    + outcome.currentName() + "'); drydock will not rename it.");
            case COLLIDED -> throw new McpToolException("Another session in this repository is already "
                    + "called '" + outcome.currentName() + "'. Choose a title that tells the two apart.");
        };
    }

    private static JsonValue renameResult(String outcome, String title) {
        return JsonObject.empty()
                .put("outcome", new JsonString(outcome))
                .put("title", new JsonString(title));
    }

    // ---- session_reclaim ----------------------------------------------------

    /**
     * The pi bridge's private hand-back: rebind this tab's tracked agent
     * conversation id to the one pi just minted with {@code /new}. Not
     * advertised in {@link #toolDescriptors()} -- the model never calls this,
     * only the bridge does, directly through {@code tools/call} -- so it is
     * reachable on the wire but invisible to {@code tools/list}.
     *
     * <p>Not charged against any MCP budget: it is housekeeping, not agent
     * spend, and a {@code /new} that the bridge could not rebind is already
     * punished by the stand-down that follows. Refused with a message the
     * bridge turns into a warning when another session already tracks or holds
     * open the new id; a rebind to the id already tracked is a silent success.
     */
    private JsonValue sessionReclaim(ManagedSessionId caller, JsonValue arguments) throws McpToolException {
        requireLiveSession(caller);
        JsonObject args = asObject(arguments);
        String newAgentSessionId = requiredStringArg(args, "agentSessionId");
        context.reclaimConversation(caller, newAgentSessionId);
        return JsonObject.empty()
                .put("outcome", new JsonString("reclaimed"))
                .put("agentSessionId", new JsonString(newAgentSessionId));
    }

    // ---- repos_list -------------------------------------------------------

    private JsonValue reposList(ManagedSessionId caller) throws McpToolException {
        requireLiveSession(caller);

        JsonArray repositories = new JsonArray(context.repositories().stream()
                .map(repo -> (JsonValue) JsonObject.empty()
                        .put("name", new JsonString(repo.name()))
                        .put("path", new JsonString(repo.path().toString()))
                        .put("branch", optionalString(repo.branch()))
                        .put("dirty", optionalBoolean(repo.dirty()))
                        .put("ahead", optionalInt(repo.ahead()))
                        .put("behind", optionalInt(repo.behind()))
                        .put("remote", new JsonBoolean(repo.remote())))
                .toList());

        return JsonObject.empty().put("repositories", repositories);
    }

    // ---- sessions_list ------------------------------------------------------

    private JsonValue sessionsList(ManagedSessionId caller) throws McpToolException {
        requireLiveSession(caller);

        JsonArray sessions = new JsonArray(context.sessions().stream()
                .map(session -> (JsonValue) JsonObject.empty()
                        .put("id", new JsonString(session.id().toString()))
                        .put("display_name", new JsonString(session.displayName()))
                        .put("repository_name", new JsonString(session.repositoryName()))
                        .put("branch", optionalString(session.branch()))
                        .put("worktree", new JsonString(session.worktree().toString()))
                        .put("status", new JsonString(session.status()))
                        .put("remote", new JsonBoolean(session.remote()))
                        .put("is_caller", new JsonBoolean(session.id().equals(caller))))
                .toList());

        return JsonObject.empty().put("sessions", sessions);
    }

    // ---- the task surface (T11: routed here, owned by TaskTools) --------

    /**
     * The task tools, dispatched to the delegate this router was built
     * with. The router owns no task logic (that is {@link TaskTools} over its
     * {@link TaskToolContext}); it owns the allowlist decision that already
     * ran at the top of {@link #call}, which is what keeps a task-enabled
     * router from widening anything else -- a session that may call task_get
     * is no closer to any tool its allowlist does not carry (P7).
     *
     * <p>The null guard is unreachable through the public constructors -- a
     * delegate-less router rejects a task name in its allowed set at
     * construction -- but the refusal stays here so that "no delegate, no
     * task tools" cannot regress into a NullPointerException through some
     * future seam.</p>
     */
    private JsonValue taskCall(ManagedSessionId caller, String tool, JsonValue arguments)
            throws McpToolException {
        if (taskTools == null) {
            throw new McpToolException("Unknown tool: " + tool);
        }
        return taskTools.call(caller, tool, asObject(arguments));
    }

    /**
     * Routes a babysitting tool to its delegate, after the same live-session
     * check every session tool makes: an ended session can neither start a
     * babysitter nor spend a rerun. The null guard mirrors {@link #taskCall}'s.
     */
    private JsonValue babysitCall(ManagedSessionId caller, String tool, JsonValue arguments)
            throws McpToolException {
        if (babysitTools == null) {
            throw new McpToolException("Unknown tool: " + tool);
        }
        requireLiveSession(caller);
        return babysitTools.call(caller, tool, asObject(arguments));
    }

    // ---- shared helpers -----------------------------------------------------

    /**
     * Every tool starts here. A token is revoked as its session ends, so this
     * is defence in depth for the window before the exit watcher notices: a
     * session whose {@code claude} has already exited keeps its tab open (so
     * the human can read the final output) and must not still be able to spend
     * budget, create worktrees or start sessions.
     */
    private void requireLiveSession(ManagedSessionId caller) throws McpToolException {
        if (context.repositoryRoot(caller).isEmpty()) {
            throw new McpToolException("Session has ended; its repository is no longer available.");
        }
        if (!context.sessionRunning(caller)) {
            throw new McpToolException("Session has ended; its claude process is no longer running.");
        }
    }

    private static JsonObject asObject(JsonValue value) {
        if (value instanceof JsonObject object) {
            return object;
        }
        return JsonObject.empty();
    }

    /** Required non-blank string argument. */
    private static String requiredStringArg(JsonObject args, String key) throws McpToolException {
        Optional<String> value = optionalStringArg(args, key);
        if (value.isEmpty()) {
            throw new McpToolException("Missing required argument '" + key + "'.");
        }
        return value.get();
    }

    /**
     * Optional string argument; blank or absent is treated as absent. A
     * present-but-wrong-typed argument (e.g. a JSON number) is rejected
     * outright rather than silently treated as absent, so the agent is told
     * "must be a string" instead of the more confusing "missing".
     */
    private static Optional<String> optionalStringArg(JsonObject args, String key) throws McpToolException {
        if (!args.has(key)) {
            return Optional.empty();
        }
        JsonValue value = args.get(key);
        if (!(value instanceof JsonString string)) {
            throw new McpToolException("Argument '" + key + "' must be a string.");
        }
        String text = string.value();
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(text);
    }

    /**
     * Optional boolean argument that refuses a wrong-typed value instead of
     * falling back to {@code defaultValue}, as {@link #optionalStringArg}
     * does.
     *
     * <p>Some clients stringify every argument -- that is why
     * {@link #optionalIntArg} exists -- and a flag that decides between
     * creating a branch and checking one out cannot be coerced quietly:
     * {@code {"existing":"true"}} read as {@code false} creates a brand-new
     * branch off the caller's HEAD with none of the branch's commits, and
     * reports it exactly as it reports an adoption.</p>
     */
    private static boolean strictBooleanArg(JsonObject args, String key, boolean defaultValue)
            throws McpToolException {
        if (!args.has(key)) {
            return defaultValue;
        }
        JsonValue value = args.get(key);
        if (!(value instanceof JsonBoolean bool)) {
            throw new McpToolException("Argument '" + key + "' must be a boolean (true or false).");
        }
        return bool.value();
    }

    /** Optional boolean argument; absent defaults to {@code defaultValue}. */
    private static boolean optionalBooleanArg(JsonObject args, String key, boolean defaultValue) {
        if (!args.has(key)) {
            return defaultValue;
        }
        JsonValue value = args.get(key);
        if (!(value instanceof JsonBoolean bool)) {
            return defaultValue;
        }
        return bool.value();
    }

    private static JsonValue optionalString(Optional<String> value) {
        return value.<JsonValue>map(JsonString::new).orElse(JsonNull.INSTANCE);
    }

    private static JsonValue optionalBoolean(Optional<Boolean> value) {
        return value.<JsonValue>map(JsonBoolean::new).orElse(JsonNull.INSTANCE);
    }

    private static JsonValue optionalInt(Optional<Integer> value) {
        return value.<JsonValue>map(JsonNumber::of).orElse(JsonNull.INSTANCE);
    }

    /**
     * @param required names of the properties the tool cannot run without.
     *                 Runtime validation rejects a missing one either way, but
     *                 a schema that omits {@code required} never tells the
     *                 model what it must send -- and a tool whose value is
     *                 being called correctly first time cannot afford that.
     */
    private static JsonValue descriptor(String name, String description, JsonObject properties,
                                        String... required) {
        JsonObject schema = JsonObject.empty()
                .put("type", new JsonString("object"))
                .put("properties", properties);
        if (required.length > 0) {
            schema = schema.put("required", new JsonArray(Stream.of(required)
                    .map(argument -> (JsonValue) new JsonString(argument))
                    .toList()));
        }
        return JsonObject.empty()
                .put("name", new JsonString(name))
                .put("description", new JsonString(description))
                .put("inputSchema", schema);
    }

    private static JsonValue schemaString(String description) {
        return JsonObject.empty()
                .put("type", new JsonString("string"))
                .put("description", new JsonString(description));
    }

    private static JsonValue schemaArray(String description) {
        return JsonObject.empty()
                .put("type", new JsonString("array"))
                .put("items", JsonObject.empty().put("type", new JsonString("object")))
                .put("description", new JsonString(description));
    }

    /**
     * An array-valued argument, whichever way the client sent it. The schema
     * says array, but a client may still send the array as a JSON string
     * (the descriptors used to declare these as strings, and models
     * stringify nested JSON); a string holding an array is accepted as that
     * array. Any other value is returned unchanged for the caller's own
     * "must be an array" refusal. A string that does not hold an array is
     * refused here, naming the argument and saying which way it missed --
     * not JSON at all (with the parser's reason, which includes its nesting
     * limit), or JSON of another shape -- so the client knows what to fix.
     */
    private static JsonValue arrayArgument(JsonObject args, String name) throws McpToolException {
        JsonValue value = args.get(name);
        if (!(value instanceof JsonString text)) {
            return value;
        }
        JsonValue parsed;
        try {
            parsed = JsonParser.parse(text.value());
        } catch (JsonParseException e) {
            throw new McpToolException(name + " must be an array (or a JSON string holding one); the string is"
                    + " not valid JSON: " + e.getMessage());
        }
        if (parsed instanceof JsonArray array) {
            return array;
        }
        throw new McpToolException(name + " must be an array (or a JSON string holding one); the string is"
                + " JSON but not an array");
    }

    private static JsonValue schemaBoolean(String description) {
        return JsonObject.empty()
                .put("type", new JsonString("boolean"))
                .put("description", new JsonString(description));
    }
}
