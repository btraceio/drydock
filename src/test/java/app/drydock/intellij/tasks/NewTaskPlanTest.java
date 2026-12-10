package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.agent.api.CreateContext;
import app.drydock.domain.ModelTiers;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionMode;
import app.drydock.intellij.tasks.NewTaskPlan.Choice;
import app.drydock.intellij.tasks.NewTaskPlan.FixedWorktree;
import app.drydock.intellij.tasks.NewTaskPlan.OpenIn;
import app.drydock.intellij.tasks.NewTaskPlan.WorkIn;
import app.drydock.projects.SharedProject;
import app.drydock.sdlc.SelectedWorkflow;
import app.drydock.sdlc.WorkflowBundle;
import app.drydock.sdlc.WorkflowTarget;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NewTaskPlanTest {

    private static final Path ROOT = Path.of("/w/drydock").toAbsolutePath();

    private static NewTaskPlan.Inputs inputs(Optional<FixedWorktree> fixed, boolean writerActive) {
        return new NewTaskPlan.Inputs(SharedProject.local(RepositoryId.newId(), ROOT, "drydock", Instant.EPOCH),
                "drydock", fixed, List.of(), AgentKind.CLAUDE, "origin/main", List.of("main", "origin/main"),
                List.of("origin"), Set.of("main", "taken-branch"), Path.of("/b").toAbsolutePath(), writerActive,
                kind -> Optional.empty(), kind -> List.of(), kind -> ModelTiers.EMPTY, kind -> false);
    }

    private static Choice choice(String name, Optional<String> instructions, SessionMode mode, WorkIn workIn,
                                 String branch, Path folder) {
        return new Choice(name, instructions, AgentKind.CLAUDE, mode, workIn, branch, "origin/main", folder,
                OpenIn.OWN_WINDOW, Optional.empty(), Optional.empty(), Optional.empty());
    }

    @Test
    void folderUsesBaseRepoAndBranch() {
        assertEquals(Path.of("/b/drydock-x").toAbsolutePath(), NewTaskPlan.folderFor(Path.of("/b").toAbsolutePath(), "drydock", "x"));
    }

    @Test
    void folderOfAPrefixedGeneratedBranchDropsThePrefixComponent() {
        // WorktreeNaming.slug keeps only the branch tail past the last '/':
        // the drydock/ prefix never duplicates into the folder name.
        assertEquals(Path.of("/b/drydock-jb-lively-coral-caribou").toAbsolutePath(),
                NewTaskPlan.folderFor(Path.of("/b").toAbsolutePath(), "drydock", "drydock/jb-lively-coral-caribou"));
    }

    @Test
    void summaryNewWorktreeExactCopy() {
        Choice choice = choice("Task-centric tool window", Optional.empty(), SessionMode.WRITES, WorkIn.NEW_WORKTREE,
                "task-centric-tool-window", Path.of("/b/drydock-task-centric-tool-window").toAbsolutePath());

        assertEquals("New branch task-centric-tool-window from origin/main in "
                        + Path.of("/b/drydock-task-centric-tool-window").toAbsolutePath(),
                NewTaskPlan.summary(inputs(Optional.empty(), false), choice));
    }

    @Test
    void summaryReadOnlyExactCopy() {
        Choice choice = choice("Explain", Optional.empty(), SessionMode.READ_ONLY, WorkIn.MAIN_CHECKOUT, "", ROOT);

        assertEquals("Runs in the main checkout of drydock",
                NewTaskPlan.summary(inputs(Optional.empty(), false), choice));
    }

    @Test
    void summaryExistingWorktreeExactCopy() {
        FixedWorktree fixed = new FixedWorktree(Path.of("/wt/drydock-old").toAbsolutePath(), "old-experiment");
        Choice choice = choice("Revive", Optional.empty(), SessionMode.WRITES, WorkIn.EXISTING_WORKTREE,
                "old-experiment", fixed.dir());

        assertEquals("In existing worktree ⑂ old-experiment", NewTaskPlan.summary(inputs(Optional.of(fixed), false),
                choice));
    }

    @Test
    void initialPromptIsEmptyWhenInstructionsBlankEvenWithName() {
        Choice choice = choice("Add a farewell method", Optional.of("  \n "), SessionMode.WRITES, WorkIn.NEW_WORKTREE,
                "add-a-farewell", Path.of("/b/drydock-add-a-farewell").toAbsolutePath());

        assertEquals(Optional.empty(), NewTaskPlan.initialPrompt(choice));
    }

    @Test
    void blankInstructionsSendNothingEvenWithASubagentModelRule() {
        Choice chat = new Choice("New task", Optional.of(" \n "), AgentKind.PI, SessionMode.WRITES,
                WorkIn.MAIN_CHECKOUT, "", "origin/main", ROOT, OpenIn.THIS_WINDOW,
                Optional.empty(), Optional.empty(), Optional.of("Use the remembered subagent models."));

        assertEquals(Optional.empty(), NewTaskPlan.initialPrompt(chat));
    }

    @Test
    void initialPromptPrependsClarifyFirst() {
        Choice choice = choice("Farewell", Optional.of("Add farewell() to Greeter.\nKeep it short."),
                SessionMode.WRITES, WorkIn.NEW_WORKTREE, "farewell", Path.of("/b/drydock-farewell").toAbsolutePath());

        String prompt = NewTaskPlan.initialPrompt(choice).orElseThrow();
        assertTrue(prompt.startsWith("Before writing any code"), prompt);
        assertTrue(prompt.contains(CreateContext.TASK_SEPARATOR), prompt);
        assertTrue(prompt.endsWith("Add farewell() to Greeter.\nKeep it short."), prompt);
        assertTrue(prompt.indexOf(CreateContext.TASK_SEPARATOR) < prompt.indexOf("Add farewell()"), prompt);
    }

    @Test
    void aSlashOneLinerIsSentExactlyAsTyped() {
        Choice withRule = new Choice("Review", Optional.of("/sphinx review"), AgentKind.PI, SessionMode.WRITES,
                WorkIn.NEW_WORKTREE, "review", "origin/main", Path.of("/b/r").toAbsolutePath(), OpenIn.OWN_WINDOW,
                Optional.empty(), Optional.empty(), Optional.of("When you dispatch subagents you MUST pass a model"));

        assertEquals(Optional.of("/sphinx review"), NewTaskPlan.initialPrompt(withRule));
    }

    @Test
    void aMultiLineTaskStartingWithSlashIsStillFramed() {
        Choice choice = choice("Review", Optional.of("/sphinx review\npay attention to the diff"),
                SessionMode.WRITES, WorkIn.NEW_WORKTREE, "review", Path.of("/b/r").toAbsolutePath());

        String prompt = NewTaskPlan.initialPrompt(choice).orElseThrow();
        assertTrue(prompt.contains(CreateContext.TASK_SEPARATOR), prompt);
        assertTrue(prompt.endsWith("/sphinx review\npay attention to the diff"), prompt);
    }

    private static Optional<SelectedWorkflow> workflow(String text) {
        return Optional.of(new SelectedWorkflow(RepositoryId.newId(), WorkflowTarget.FREE_FORM_PRE_PROMPT,
                new SelectedWorkflow.SourceDescriptor(SelectedWorkflow.SourceKind.INLINE, "newTask.prePrompt",
                        Optional.empty()), text, WorkflowBundle.empty(), "d"));
    }

    private static Choice piChoice(String task, Optional<String> rule) {
        return new Choice("t", Optional.of(task), AgentKind.PI, SessionMode.WRITES, WorkIn.MAIN_CHECKOUT, "",
                "origin/main", ROOT, OpenIn.THIS_WINDOW, Optional.empty(), Optional.empty(), rule);
    }

    @Test
    void unconfiguredLookupIsByteIdenticalToTheBuiltInFraming() {
        for (Optional<String> rule : List.of(Optional.<String>empty(), Optional.of("RULE"))) {
            for (String task : List.of("Add it.\nTwice.", "/sphinx review", " \n ", "  keep \r\n bytes\n")) {
                Choice c = piChoice(task, rule);
                assertEquals(NewTaskPlan.initialPrompt(c),
                        NewTaskPlan.initialPrompt(c, () -> Optional.empty()), task);
            }
        }
        assertEquals(CLARIFY_FIRST_FOR_TEST + "Quickly understand", NewTaskPlan.initialPrompt(piChoice("x", Optional.empty()))
                .orElseThrow().substring(0, CLARIFY_FIRST_FOR_TEST.length() + "Quickly understand".length()));
    }

    private static final String CLARIFY_FIRST_FOR_TEST = "Before writing any code, thoroughly clarify this request: "
            + "brainstorm to pin down the exact requirements, and confirm them before implementing.\n\n";

    @Test
    void nativeCommandAndBlankNeverAskForTheWorkflow() {
        AtomicInteger asked = new AtomicInteger();
        for (String task : List.of("/sphinx review", "  /sphinx review  ", "", " \n\t ")) {
            Optional<String> out = NewTaskPlan.initialPrompt(piChoice(task, Optional.of("RULE")), () -> {
                asked.incrementAndGet();
                return workflow("POLICY");
            });
            assertEquals(task.isBlank() ? Optional.empty() : Optional.of(task), out, task);
        }
        assertEquals(0, asked.get());
        assertEquals(1, askedFor("prose", asked));
    }

    private static int askedFor(String task, AtomicInteger asked) {
        NewTaskPlan.initialPrompt(piChoice(task, Optional.empty()), () -> {
            asked.incrementAndGet();
            return Optional.empty();
        });
        return asked.get();
    }

    @Test
    void configuredPolicyReplacesOnlyClarifyAndKeepsTitleSeparatorAndTaskBytes() {
        String task = "  do it\r\n\tkeep  bytes \n";
        String prompt = NewTaskPlan.initialPrompt(piChoice(task, Optional.empty()), () -> workflow("MY-POLICY\n"))
                .orElseThrow();
        assertTrue(prompt.startsWith("MY-POLICY\n\nQuickly understand the gist"), prompt);
        assertFalse(prompt.contains("Before writing any code"), prompt);
        int at = prompt.indexOf(CreateContext.TASK_SEPARATOR);
        assertEquals(at, prompt.lastIndexOf(CreateContext.TASK_SEPARATOR));
        assertEquals("\n" + task, prompt.substring(at + CreateContext.TASK_SEPARATOR.length()));
    }

    @Test
    void configuredPromptDropsTheLegacyRoleRuleForANeutralOneOnlyWithSubagents() {
        Choice withRule = new Choice("t", Optional.of("task"), AgentKind.CLAUDE, SessionMode.WRITES,
                WorkIn.MAIN_CHECKOUT, "", "origin/main", ROOT, OpenIn.THIS_WINDOW, Optional.empty(),
                Optional.of(new ModelTiers(Optional.of("opus"), Optional.empty(), Optional.empty())),
                Optional.of("LEGACY-ROLE-RULE"));
        String prompt = NewTaskPlan.initialPrompt(withRule, () -> workflow("P")).orElseThrow();
        assertFalse(prompt.contains("LEGACY-ROLE-RULE"), prompt);
        assertTrue(prompt.contains("If you choose to dispatch subagents"), prompt);
    }

    @Test
    void slashOneLinerDetection() {
        assertTrue(NewTaskPlan.isSlashOneLiner("/review"));
        assertTrue(NewTaskPlan.isSlashOneLiner("  /review  \n"));
        assertFalse(NewTaskPlan.isSlashOneLiner("/review\nthen more"));
        assertFalse(NewTaskPlan.isSlashOneLiner("review /path"));
        assertFalse(NewTaskPlan.isSlashOneLiner(""));
    }

    @Test
    void initialPromptAsksForAnEarlyTitleAndKeepsItCurrentInEveryWorkLocation() {
        for (WorkIn workIn : WorkIn.values()) {
            Choice task = choice("Temporary label", Optional.of("Fix the parser."), SessionMode.WRITES,
                    workIn, "curious-mossy-otter", Path.of("/b/parser").toAbsolutePath());

            String prompt = NewTaskPlan.initialPrompt(task).orElseThrow();
            assertTrue(prompt.contains("call session_rename"), prompt);
            assertTrue(prompt.contains("before substantial investigation or implementation"), prompt);
            assertTrue(prompt.contains("when the task materially changes"), prompt);
            assertTrue(prompt.contains("title pinned by the human"), prompt);
            assertTrue(prompt.contains("not its branch or worktree folder"), prompt);
            assertTrue(prompt.indexOf("session_rename") < prompt.indexOf("Fix the parser."), prompt);
            assertTrue(prompt.endsWith("Fix the parser."), prompt);
            assertFalse(prompt.contains("Temporary label"), prompt);
        }
    }

    @Test
    void initialPromptRidesTheSubagentModelRuleInTheFramingBeforeTheSeparator() {
        Choice withRule = new Choice("Farewell", Optional.of("Do the thing."), AgentKind.CLAUDE,
                SessionMode.WRITES, WorkIn.NEW_WORKTREE, "farewell", "origin/main", Path.of("/b/f").toAbsolutePath(),
                OpenIn.OWN_WINDOW, Optional.empty(), Optional.empty(),
                Optional.of("When you dispatch subagents you MUST pass an explicit model"));

        String prompt = NewTaskPlan.initialPrompt(withRule).orElseThrow();
        assertTrue(prompt.contains("\n\nWhen you dispatch subagents you MUST pass an explicit model"), prompt);
        // The rule is framing, not task: it rides before the separator so the
        // task half stays the user's words only (the pi extension splits there).
        assertTrue(prompt.indexOf("MUST") < prompt.indexOf(CreateContext.TASK_SEPARATOR), prompt);
        assertTrue(prompt.indexOf(CreateContext.TASK_SEPARATOR) < prompt.indexOf("Do the thing."), prompt);
    }

    @Test
    void initialPromptWithoutAModelRuleAddsNoSubagentRules() {
        Choice noRule = new Choice("Farewell", Optional.of("Do the thing."), AgentKind.CLAUDE,
                SessionMode.WRITES, WorkIn.NEW_WORKTREE, "farewell", "origin/main", Path.of("/b/f").toAbsolutePath(),
                OpenIn.OWN_WINDOW, Optional.empty(), Optional.empty(), Optional.empty());

        String prompt = NewTaskPlan.initialPrompt(noRule).orElseThrow();
        assertFalse(prompt.contains("MUST"), prompt);
    }

    @Test
    void blankNameNoLongerRefuses() {
        // A blank description names the task "New task" and starts at the
        // agent's own prompt; nothing left to refuse before the branch checks.
        Choice choice = choice("  ", Optional.empty(), SessionMode.WRITES, WorkIn.NEW_WORKTREE, "task", Path.of("/b/task").toAbsolutePath());

        assertEquals(Optional.empty(),
                NewTaskPlan.refusal(inputs(Optional.empty(), false), choice, folder -> false));
    }

    @Test
    void blankInstructionsPromptNothing() {
        Choice chat = choice("New task", Optional.empty(), SessionMode.WRITES, WorkIn.MAIN_CHECKOUT,
                "", Path.of("/b/main").toAbsolutePath());

        assertEquals(Optional.empty(), NewTaskPlan.initialPrompt(chat));
    }

    @Test
    void nameIsTheFirstNonBlankLineStrippedOfMarkdown() {
        assertEquals("Fix the parser", NewTaskPlan.nameFor("\n  \n- Fix the parser\nThen keep it short."));
        assertEquals("Fix the parser", NewTaskPlan.nameFor("## Fix the parser"));
        assertEquals("Fix the parser", NewTaskPlan.nameFor("1. Fix the parser"));
        assertEquals("Fix the parser", NewTaskPlan.nameFor("- ## Fix the parser"));
        assertEquals("Fix the parser", NewTaskPlan.nameFor("   Fix the parser.   "));
        assertEquals("Fix the parser", NewTaskPlan.nameFor("Fix the parser:  \nthen keep it short"));
    }

    @Test
    void longNameIsCutAtAWordBoundary() {
        assertEquals("Make the worktree pruning pass respect an external filter",
                NewTaskPlan.nameFor("Make the worktree pruning pass respect an external filter that the caller "
                        + "supplies instead of its own"));
    }

    @Test
    void unusableDescriptionFallsBackToNewTask() {
        assertEquals("New task", NewTaskPlan.nameFor("!!!"));
        assertEquals("New task", NewTaskPlan.nameFor("🚀 🚀"));
        assertEquals("New task", NewTaskPlan.nameFor("   \n "));
        assertEquals("New task", NewTaskPlan.nameFor("---"));
        assertEquals("New task", NewTaskPlan.nameFor(null));
    }

    @Test
    void refusesTakenBranch() {
        Choice choice = choice("T", Optional.empty(), SessionMode.WRITES, WorkIn.NEW_WORKTREE, "taken-branch",
                Path.of("/b/x").toAbsolutePath());

        assertEquals(Optional.of("A branch named taken-branch already exists. Choose another name."),
                NewTaskPlan.refusal(inputs(Optional.empty(), false), choice, folder -> false));
    }

    @Test
    void refusesExistingNonEmptyFolder() {
        Path folder = Path.of("/b/drydock-x").toAbsolutePath();
        Choice choice = choice("T", Optional.empty(), SessionMode.WRITES, WorkIn.NEW_WORKTREE, "x", folder);

        assertEquals(Optional.of(Path.of("/b/drydock-x").toAbsolutePath() + " already exists and is not empty."),
                NewTaskPlan.refusal(inputs(Optional.empty(), false), choice, folder::equals));
    }

    @Test
    void refusesInvalidBranchName() {
        Choice choice = choice("T", Optional.empty(), SessionMode.WRITES, WorkIn.NEW_WORKTREE, "bad..name",
                Path.of("/b/x").toAbsolutePath());

        assertTrue(NewTaskPlan.refusal(inputs(Optional.empty(), false), choice, folder -> false).isPresent());
    }

    @Test
    void mainCheckoutNeedsNoBranchOrFolder() {
        Choice choice = choice("T", Optional.empty(), SessionMode.READ_ONLY, WorkIn.MAIN_CHECKOUT, "", ROOT);

        assertEquals(Optional.empty(), NewTaskPlan.refusal(inputs(Optional.empty(), false), choice, folder -> true));
    }

    @Test
    void warnsWritesInMainWithActiveWriter() {
        Choice choice = choice("T", Optional.empty(), SessionMode.WRITES, WorkIn.MAIN_CHECKOUT, "", ROOT);

        assertEquals(Optional.of("Another writing agent is active in the main checkout. Two writers can overwrite "
                        + "each other."),
                NewTaskPlan.warning(inputs(Optional.empty(), true), choice));
        assertEquals(Optional.of("A writing agent in the main checkout shares the tree with your own edits."),
                NewTaskPlan.warning(inputs(Optional.empty(), false), choice));
        assertEquals(Optional.empty(), NewTaskPlan.warning(inputs(Optional.empty(), true),
                choice("T", Optional.empty(), SessionMode.READ_ONLY, WorkIn.MAIN_CHECKOUT, "", ROOT)));
    }

    @Test
    void primaryLabel() {
        assertEquals("Start task", NewTaskPlan.primaryLabel(false));
        assertEquals("Start anyway", NewTaskPlan.primaryLabel(true));
    }

    @Test
    void refusesWhenNoAgentIsAvailable() {
        Choice noAgent = new Choice("T", Optional.empty(), null, SessionMode.WRITES, WorkIn.NEW_WORKTREE, "x",
                "origin/main", Path.of("/b/x").toAbsolutePath(), OpenIn.OWN_WINDOW, Optional.empty(), Optional.empty(),
                Optional.empty());

        assertEquals(Optional.of("No agent is installed. Install Claude, Codex or pi to start a task."),
                NewTaskPlan.refusal(inputs(Optional.empty(), false), noAgent, folder -> false));
    }

    @Test
    void refusesARelativeFolder() {
        Choice relative = choice("T", Optional.empty(), SessionMode.WRITES, WorkIn.NEW_WORKTREE, "x", Path.of("."));

        assertEquals(Optional.of("Choose a full folder path for the worktree."),
                NewTaskPlan.refusal(inputs(Optional.empty(), false), relative, folder -> false));
    }

    @Test
    void theDialogDefaultsToThisWindow() {
        assertEquals(OpenIn.THIS_WINDOW, NewTaskPreset.empty().openIn());
        assertEquals(Optional.empty(), NewTaskPreset.empty().fixedMode());
    }
}
