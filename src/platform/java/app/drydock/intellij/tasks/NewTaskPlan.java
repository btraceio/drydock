package app.drydock.intellij.tasks;

import app.drydock.agent.api.Agent;
import app.drydock.agent.api.AgentKind;
import app.drydock.agent.api.CreateContext;
import app.drydock.domain.ModelTiers;
import app.drydock.domain.SessionMode;
import app.drydock.domain.PullRequestTarget;
import app.drydock.git.BranchNameRules;
import app.drydock.git.WorktreeNaming;
import app.drydock.projects.SharedProject;
import app.drydock.sdlc.SelectedWorkflow;
import app.drydock.review.ReviewInstructions;
import app.drydock.sdlc.WorkflowPromptComposer;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The decisions behind the New task dialog, free of Swing: the generated
 * branch and folder, the one-line summary, what blocks Start, and what the
 * agent is told.
 *
 * <p>A task is named for people; the name labels the task in the tree and
 * on its tab and is <b>never</b> sent to the agent. What the agent is told
 * is the optional instructions, and nothing when they are empty — the agent
 * then opens at its own prompt.</p>
 */
public final class NewTaskPlan {

    /** Where the task works. */
    public enum WorkIn { NEW_WORKTREE, MAIN_CHECKOUT, EXISTING_WORKTREE }

    /**
     * Which window shows it: this one — as a tab, hosted when the task's
     * worktree is another project's (cross-project tabs) — or the
     * worktree's own window, opened or reused.
     */
    public enum OpenIn { THIS_WINDOW, OWN_WINDOW }

    /** A worktree the task must use: opened from {@code Start ▸} or a worktree's {@code ＋}. */
    public record FixedWorktree(Path dir, String branch) {
        public FixedWorktree {
            Objects.requireNonNull(dir, "dir");
            Objects.requireNonNull(branch, "branch");
        }
    }

    /** Everything resolved off the EDT before the dialog opens. */
    public record Inputs(SharedProject project, String repoName, Optional<FixedWorktree> fixedWorktree,
                         List<Agent> agents, AgentKind preselected, String defaultStart, List<String> startPoints,
                         List<String> remoteNames, Set<String> takenBranches, Path worktreeBase,
                         String branchAttribution,
                         boolean writerActiveInMain, Function<AgentKind, Optional<String>> lastUsedModel,
                         Function<AgentKind, List<String>> modelSuggestions,
                         Function<AgentKind, ModelTiers> lastUsedTiers,
                         Predicate<AgentKind> supportsSubagents,
                         Predicate<AgentKind> evalAvailable) {
        public Inputs {
            Objects.requireNonNull(project, "project");
            Objects.requireNonNull(fixedWorktree, "fixedWorktree");
            agents = List.copyOf(agents);
            startPoints = List.copyOf(startPoints);
            remoteNames = List.copyOf(remoteNames);
            takenBranches = Set.copyOf(takenBranches);
            Objects.requireNonNull(branchAttribution, "branchAttribution");
            Objects.requireNonNull(lastUsedModel, "lastUsedModel");
            Objects.requireNonNull(modelSuggestions, "modelSuggestions");
            Objects.requireNonNull(lastUsedTiers, "lastUsedTiers");
            Objects.requireNonNull(supportsSubagents, "supportsSubagents");
            Objects.requireNonNull(evalAvailable, "evalAvailable");
        }

        /** Today's signature, delegating with {@code branchAttribution = ""}: a dialog whose
         * inputs were resolved before attribution existed generates unprefixed-token names. */
        public Inputs(SharedProject project, String repoName, Optional<FixedWorktree> fixedWorktree,
                      List<Agent> agents, AgentKind preselected, String defaultStart, List<String> startPoints,
                      List<String> remoteNames, Set<String> takenBranches, Path worktreeBase,
                      boolean writerActiveInMain, Function<AgentKind, Optional<String>> lastUsedModel,
                      Function<AgentKind, List<String>> modelSuggestions,
                      Function<AgentKind, ModelTiers> lastUsedTiers,
                      Predicate<AgentKind> supportsSubagents) {
            this(project, repoName, fixedWorktree, agents, preselected, defaultStart, startPoints,
                    remoteNames, takenBranches, worktreeBase, "", writerActiveInMain, lastUsedModel,
                    modelSuggestions, lastUsedTiers, supportsSubagents, kind -> false);
        }
    }

    /**
     * What the user chose. {@code branch} and {@code folder} only mean something for a new worktree.
     *
     * <p>{@code tiers} are the subagent model tiers picked for the launch:
     * empty when the pickers were not shown (the launch records nothing and
     * the remembered tiers stay), present -- possibly all-empty, which
     * clears them -- when they were; {@code
     * subagentModelRule} is the prompt's subagent model rules clause, fully
     * composed by the dialog (it needs the preset's role mapping, the
     * harness's subagent capability and the starting model, none of which
     * travel on a Choice) or empty when the launch carries none. The rule is
     * appended to the prompt by {@link #initialPrompt(Choice)}; the tiers
     * themselves ride the launch chain so the launch records them, exactly
     * like the starting model.</p>
     *
     * <p>{@code onWorkspaceBox} is the dialog's per-launch remote offer (the
     * workspace-box arm): true only when the user checked "Run on workspace
     * box" while every gating condition held. The convenience constructor
     * below keeps it false for every pre-existing construction site, so every
     * launch that does not come from a gated New task dialog checkbox is a
     * local launch byte-identical to before.</p>
     */
    public record Choice(String name, Optional<String> instructions, AgentKind agent, SessionMode mode, WorkIn workIn,
                         String branch, String start, Path folder, OpenIn openIn, Optional<String> model,
                         Optional<ModelTiers> tiers, Optional<String> subagentModelRule, boolean onWorkspaceBox,
                         Optional<PullRequestTarget> targetPullRequest, boolean eval) {
        public Choice {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(instructions, "instructions");
            Objects.requireNonNull(workIn, "workIn");
            Objects.requireNonNull(openIn, "openIn");
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(tiers, "tiers");
            Objects.requireNonNull(subagentModelRule, "subagentModelRule");
            Objects.requireNonNull(targetPullRequest, "targetPullRequest");
        }

        public Choice(String name, Optional<String> instructions, AgentKind agent, SessionMode mode, WorkIn workIn,
                      String branch, String start, Path folder, OpenIn openIn, Optional<String> model,
                      Optional<ModelTiers> tiers, Optional<String> subagentModelRule) {
            this(name, instructions, agent, mode, workIn, branch, start, folder, openIn, model, tiers,
                    subagentModelRule, false);
        }

        /** Today's signature, delegating with {@code onWorkspaceBox = false}: a launch that
         * never saw the checkbox is a local launch, exactly as before the component existed. */
        public Choice(String name, Optional<String> instructions, AgentKind agent, SessionMode mode, WorkIn workIn,
                      String branch, String start, Path folder, OpenIn openIn, Optional<String> model,
                      Optional<ModelTiers> tiers, Optional<String> subagentModelRule, boolean onWorkspaceBox) {
            this(name, instructions, agent, mode, workIn, branch, start, folder, openIn, model, tiers,
                    subagentModelRule, onWorkspaceBox, Optional.empty(), false);
        }

        public Choice(String name, Optional<String> instructions, AgentKind agent, SessionMode mode, WorkIn workIn,
                      String branch, String start, Path folder, OpenIn openIn, Optional<String> model,
                      Optional<ModelTiers> tiers, Optional<String> subagentModelRule, boolean onWorkspaceBox,
                      Optional<PullRequestTarget> targetPullRequest) {
            this(name, instructions, agent, mode, workIn, branch, start, folder, openIn, model, tiers,
                    subagentModelRule, onWorkspaceBox, targetPullRequest, false);
        }
    }

    /** The label used when the description leaves nothing usable for a name. */
    private static final String FALLBACK_NAME = "New task";

    /** A task label longer than this is cut at a word boundary. */
    private static final int NAME_LIMIT = 60;

    private NewTaskPlan() {
    }

    /** Agents the dialog offers: the coding agents, not a plain terminal. */
    public static boolean offersAgent(AgentKind kind) {
        return kind != AgentKind.TERMINAL;
    }

    /**
     * The task's label, inferred from the description: its first non-blank
     * line with markdown markers stripped, whitespace collapsed, and cut at
     * a word boundary. The name is a label for people and is never sent to
     * the agent; text without a usable word becomes {@code New task}.
     */
    public static String nameFor(String instructions) {
        if (instructions == null) {
            return FALLBACK_NAME;
        }
        String line = "";
        for (String candidate : instructions.split("\\n", -1)) {
            String stripped = stripMarkdown(candidate).strip();
            if (!stripped.isEmpty()) {
                line = stripped;
                break;
            }
        }
        if (!usable(line)) {
            return FALLBACK_NAME;
        }
        String name = line.length() <= NAME_LIMIT ? line : cutAtWord(line);
        String unpunctuated = name.replaceAll("[\\s.,:;!?—–-]+$", "");
        return unpunctuated.isEmpty() ? name : unpunctuated;
    }

    /** Repeats so nested markers go too: {@code "- ## Title"} loses both. */
    private static String stripMarkdown(String line) {
        String stripped = line.stripLeading();
        while (true) {
            String next = stripped.replaceFirst("^(#{1,6}|[-*+]|\\d+[.)]|>)\\s+", "");
            if (next.equals(stripped)) {
                return stripped;
            }
            stripped = next;
        }
    }

    /** {@code "!!!"} and emoji-only lines label nothing. */
    private static boolean usable(String line) {
        return line.chars().anyMatch(Character::isLetterOrDigit);
    }

    private static String cutAtWord(String line) {
        int cut = line.lastIndexOf(' ', NAME_LIMIT);
        if (cut < NAME_LIMIT / 2) {
            // One long word survives whole rather than vanishing.
            return line.substring(0, NAME_LIMIT).strip();
        }
        return line.substring(0, cut);
    }

    /**
     * {@code <base>/<repo>-<branch slug>}.
     * WorktreeNaming.slug drops everything through the last slash and falls back to "worktree".
     * Keep that slugging confined to folders; generated branch names must not pass through it.
     */
    public static Path folderFor(Path base, String repoName, String branch) {
        return WorktreeNaming.defaultDirectory(base, Optional.of(base), repoName, branch);
    }

    /** The one line under the agent and mode. */
    public static String summary(Inputs in, Choice choice) {
        return switch (choice.workIn()) {
            case EXISTING_WORKTREE -> "In existing worktree ⑂ " + choice.branch();
            case MAIN_CHECKOUT -> "Runs in the main checkout of " + in.repoName();
            case NEW_WORKTREE -> "New branch " + choice.branch() + " from " + choice.start() + " in "
                    + abbreviateHome(choice.folder());
        };
    }

    /**
     * Why Start must stay disabled, if it must. {@code folderOccupied}
     * answers whether a folder exists and is not empty (I/O, injected).
     */
    public static Optional<String> refusal(Inputs in, Choice choice, Predicate<Path> folderOccupied) {
        if (choice.agent() == null) {
            // Checked here, not after: the launch would otherwise create the
            // worktree and the window before failing.
            return Optional.of("No agent is installed. Install Claude, Codex or pi to start a task.");
        }
        if (choice.workIn() != WorkIn.NEW_WORKTREE) {
            return Optional.empty();
        }
        String branch = choice.branch().strip();
        if (branch.isEmpty()) {
            return Optional.of("Give the branch a name.");
        }
        Optional<BranchNameRules.Refusal> invalid = BranchNameRules.check(branch, in.remoteNames());
        if (invalid.isPresent()) {
            return Optional.of(BranchNameRules.humanSentence(invalid.get()));
        }
        if (!choice.folder().isAbsolute()) {
            return Optional.of("Choose a full folder path for the worktree.");
        }
        if (in.takenBranches().contains(branch)) {
            return Optional.of("A branch named " + branch + " already exists. Choose another name.");
        }
        if (folderOccupied.test(choice.folder())) {
            return Optional.of(choice.folder() + " already exists and is not empty.");
        }
        return Optional.empty();
    }

    /** A caution that leaves Start enabled but renames it {@code Start anyway}. */
    public static Optional<String> warning(Inputs in, Choice choice) {
        if (choice.mode() != SessionMode.WRITES || choice.workIn() != WorkIn.MAIN_CHECKOUT) {
            return Optional.empty();
        }
        return Optional.of(in.writerActiveInMain()
                ? "Another writing agent is active in the main checkout. Two writers can overwrite each other."
                : "A writing agent in the main checkout shares the tree with your own edits.");
    }

    /**
     * Prepended to the New task dialog's instructions: the agent must
     * clarify and settle the exact requirements before it writes code, not
     * run off with a half-specified prompt.
     */
    private static final String CLARIFY_FIRST = "Before writing any code, thoroughly clarify this request: "
            + "brainstorm to pin down the exact requirements, and confirm them before implementing.\n\n";

    private static final String TITLE_GUIDANCE = "Quickly understand the gist of this task, then call session_rename "
            + "with a short, descriptive title before substantial investigation or implementation. "
            + "Keep the title updated when the task materially changes. Respect a title pinned by the human; "
            + "if another session already uses your title, choose a distinct one. "
            + "Rename only the session, not its branch or worktree folder.\n\n";

    /**
     * True when the instructions are exactly one harness command: a single
     * line starting with {@code /}. Such a task goes to the agent as typed --
     * framing it or appending the subagent model rule would corrupt the
     * command, and the pi extension expands a leading {@code /} into the
     * command it names.
     */
    public static boolean isSlashOneLiner(String text) {
        String stripped = text.strip();
        return stripped.startsWith("/") && stripped.indexOf('\n') < 0;
    }

    /**
     * What the agent is told on start, or nothing when the instructions are
     * blank. Never send the temporary name.
     *
     * <p>A {@code /} one-liner is returned exactly as typed: no framing, no
     * model rule (see {@link #isSlashOneLiner}).</p>
     *
     * <p>Anything else is drydock's framing -- clarify-first, title guidance,
     * then the subagent model rule when one was composed -- followed by
     * {@link CreateContext#TASK_SEPARATOR} and the task. The rule rides in
     * the framing half, before the separator: the task half must stay the
     * user's words only, because the pi initial-prompt extension splits the
     * prompt there and delivers the halves on separate channels. The CLIs
     * that take a single positional prompt receive the same text whole.</p>
     */
    public static Optional<String> initialPrompt(Choice choice) {
        return choice.instructions().filter(text -> !text.isBlank()).map(text -> {
            if (isSlashOneLiner(text)) {
                return text;
            }
            return defaultFraming(choice) + CreateContext.TASK_SEPARATOR + "\n" + text;
        });
    }

    /**
     * {@link #initialPrompt(Choice)} for a free-form task whose project
     * workflow is looked up lazily. Blank instructions and a {@code /}
     * one-liner return before {@code workflow} is asked, so a bypassed
     * invocation never touches configuration. An empty answer is the
     * built-in framing, byte for byte; a selected workflow is composed by
     * {@link WorkflowPromptComposer}: its policy replaces only the
     * clarify-first slot, and title guidance, the neutral tier rule, the
     * unchanged separator and the task bytes are kept.
     */
    public static Optional<String> initialPrompt(Choice choice, Supplier<Optional<SelectedWorkflow>> workflow) {
        Optional<String> text = choice.instructions().filter(t -> !t.isBlank());
        if (text.isEmpty() || isSlashOneLiner(text.get())) {
            return initialPrompt(choice);
        }
        Optional<SelectedWorkflow> selected = workflow.get();
        if (selected.isEmpty()) {
            return initialPrompt(choice);
        }
        return WorkflowPromptComposer.compose(new WorkflowPromptComposer.Input(
                WorkflowPromptComposer.Origin.FREE_FORM, selected, CLARIFY_FIRST, "", text.get(),
                Optional.empty(), Optional.empty(), Optional.of(TITLE_GUIDANCE), Optional.empty(),
                choice.tiers(), choice.subagentModelRule().isPresent())).initialPrompt();
    }

    /** The framing a non-slash launch carries, exposed for the batch triage prompt composer. */
    static String clarifyFirst() {
        return CLARIFY_FIRST;
    }

    static String titleGuidance() {
        return TITLE_GUIDANCE;
    }

    static Optional<String> subagentModelRule(NewTaskPreset preset, ModelTiers tiers, Optional<String> starting,
                                               boolean supportsSubagents) {
        if (preset.tierRoles().isEmpty() || tiers.isEmpty() || !supportsSubagents) {
            return Optional.empty();
        }
        String assignments = preset.tierRoles().get()
                .replace("{STRONG}", ReviewInstructions.tierModel(tiers.resolved(ModelTiers.Tier.STRONG, starting)))
                .replace("{MID}", ReviewInstructions.tierModel(tiers.resolved(ModelTiers.Tier.MID, starting)))
                .replace("{LOW}", ReviewInstructions.tierModel(tiers.resolved(ModelTiers.Tier.LOW, starting)));
        return Optional.of(ReviewInstructions.subagentModelRules(assignments));
    }

    private static String defaultFraming(Choice choice) {
        return choice.subagentModelRule()
                .map(rule -> CLARIFY_FIRST + TITLE_GUIDANCE + rule + "\n\n")
                .orElse(CLARIFY_FIRST + TITLE_GUIDANCE);
    }

    public static String primaryLabel(boolean warned) {
        return warned ? "Start anyway" : "Start task";
    }

    private static String abbreviateHome(Path folder) {
        Path home = Path.of(System.getProperty("user.home"));
        return folder.startsWith(home) ? "~/" + home.relativize(folder) : folder.toString();
    }
}
