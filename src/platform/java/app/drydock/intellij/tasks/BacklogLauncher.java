package app.drydock.intellij.tasks;

import app.drydock.agent.api.Agent;
import app.drydock.agent.api.AgentKind;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ModelTiers;
import app.drydock.domain.SessionMode;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.actions.SessionDialogs.PreparedSessionCallback;
import app.drydock.intellij.tasks.NewTaskPlan.Choice;
import app.drydock.intellij.tasks.NewTaskPlan.Inputs;
import app.drydock.intellij.tasks.NewTaskPlan.OpenIn;
import app.drydock.intellij.tasks.NewTaskPlan.WorkIn;
import app.drydock.intellij.tasks.TaskLauncher.WorkflowHandoff;
import app.drydock.sdlc.WorkflowResolution.WorkflowProblem;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Builds the same issue implementation launch as the single-issue dialog, using project defaults. */
final class BacklogLauncher {
    private BacklogLauncher() { }

    static CompletableFuture<ManagedAgentSession> launch(Project project, Inputs inputs, AgentKind agent,
                                                         BacklogIssue issue, BacklogLaunchOrder order,
                                                         PreparedSessionCallback callback) {
        NewTaskPreset preset = issue.preset();
        NewTaskDialog.Workflow workflow = new TaskLauncher.WorkflowWiring(DrydockPluginService.getInstance(),
                inputs.project().root()).workflow(preset, false).orElseThrow();
        CompletableFuture<String> methodology = new CompletableFuture<>();
        WorkflowInvocationController controller = workflow.controller().apply(new WorkflowInvocationController.Ui() {
            // The batch and the subsequent worktree launch already expose progress.
            @Override public void progress(boolean shown) { }

            @Override public void ready(String seed, boolean edited) {
                methodology.complete(seed);
            }

            @Override public void invalidSource(WorkflowProblem problem) {
                failed(problem.configKey() + ": " + problem.message());
            }

            @Override public void failed(String message) {
                methodology.completeExceptionally(new IllegalStateException(message));
            }
        });
        // Only preparation is timed: the controller delivers directly on its background thread.
        // A modal dialog can delay the ordered EDT handoff, but cannot invalidate a ready workflow.
        var prepared = methodology.orTimeout(30, TimeUnit.SECONDS).exceptionally(failure -> {
            controller.cancel();
            if (failure instanceof TimeoutException) {
                throw new IllegalStateException("Issue workflow preparation timed out", failure);
            }
            throw new CompletionException(failure);
        });
        var result = order.submit(prepared, seed -> {
            if (project.isDisposed() || ApplicationManager.getApplication().isDisposeInProgress()) {
                throw new IllegalStateException("The backlog's IDE window closed before launch");
            }
            var accepted = controller.accept().orElseThrow(() ->
                    new IllegalStateException("The issue workflow was not prepared"));
            WorkflowHandoff handoff = accepted.selection().workflow()
                    .map(staged -> new WorkflowHandoff(controller, staged.invocationId(),
                            accepted.selection().bytes())).orElse(null);
            return TaskLauncher.startBacklog(project, inputs, choice(inputs, agent, issue, seed), callback, handoff);
        }).whenComplete((session, failure) -> {
            if (failure != null) controller.cancel();
        });
        try {
            controller.prepare(workflow.request().apply(agent),
                    new WorkflowInvocationState.Input(preset.workflowTarget().orElseThrow().name(), ""));
        } catch (RuntimeException e) {
            methodology.completeExceptionally(e);
        }
        return result;
    }

    /** Match the local Implement dialog: remember an enabled coding agent, otherwise pick its first one. */
    static Optional<AgentKind> codingAgent(AgentKind preferred, List<Agent> agents) {
        return selectCodingAgent(preferred, agents.stream().filter(Agent::isAvailable).map(Agent::kind).toList());
    }

    static Optional<AgentKind> selectCodingAgent(AgentKind preferred, List<AgentKind> available) {
        if (preferred != null && NewTaskPlan.offersAgent(preferred) && available.contains(preferred)) {
            return Optional.of(preferred);
        }
        return available.stream().filter(NewTaskPlan::offersAgent).findFirst();
    }

    static Choice choice(Inputs inputs, AgentKind kind, BacklogIssue issue, String seed) {
        NewTaskPreset preset = issue.preset();
        String branch = issue.branch(inputs.branchAttribution());
        Optional<String> model = inputs.lastUsedModel().apply(kind);
        boolean supportsSubagents = inputs.supportsSubagents().test(kind);
        Optional<ModelTiers> tiers = supportsSubagents && preset.tierRoles().isPresent()
                ? Optional.of(inputs.lastUsedTiers().apply(kind)) : Optional.empty();
        String text = preset.launchInstructions(seed.isEmpty() ? preset.instructions().orElse("") : seed);
        return new Choice(preset.name(), Optional.of(text), kind, SessionMode.WRITES, WorkIn.NEW_WORKTREE,
                branch, inputs.defaultStart(), NewTaskPlan.folderFor(inputs.worktreeBase(), inputs.repoName(), branch),
                OpenIn.THIS_WINDOW, model, tiers,
                tiers.flatMap(value -> NewTaskPlan.subagentModelRule(preset, value, model, supportsSubagents)));
    }
}
