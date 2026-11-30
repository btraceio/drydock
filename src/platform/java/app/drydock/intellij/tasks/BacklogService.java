package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryId;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.actions.SessionDialogs.PreparedSessionCallback;
import app.drydock.intellij.tasks.BacklogDispatch.Attempt;
import app.drydock.intellij.tasks.BacklogDispatch.Run;
import app.drydock.intellij.tasks.NewTaskPlan.Inputs;
import app.drydock.projects.SharedProject;

import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.project.ProjectManagerListener;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/** One in-memory implementation dispatcher for all Drydock windows. State transitions run on the EDT. */
@Service(Service.Level.APP)
public final class BacklogService implements Disposable {
    private static final Logger LOG = Logger.getInstance(BacklogService.class);
    private static final String TITLE = "Process backlog";

    record Scope(RepositoryId repository, String jiraGroupId) { }

    private final BacklogDispatch<BacklogIssue, ManagedSessionId> dispatch = new BacklogDispatch<>(BacklogIssue::identity);
    private final Map<Scope, Batch> batches = new HashMap<>();
    private volatile boolean disposed;

    public BacklogService() {
        ApplicationManager.getApplication().getMessageBus().connect(this)
                .subscribe(ProjectManager.TOPIC, new ProjectManagerListener() {
                    @Override public void projectClosing(@NotNull Project project) {
                        // Closing the launch window must not refill the queue while that window is being disposed.
                        List.copyOf(batches.values()).stream().filter(batch -> batch.project == project)
                                .forEach(BacklogService.this::close);
                    }
                });
    }

    static BacklogService getInstance() {
        return ApplicationManager.getApplication().getService(BacklogService.class);
    }

    /** Removing a group also removes its Cancel action, so discard its queue before rebuilding the tree. */
    static void jiraGroupDeleted(RepositoryId repository, String groupId) {
        var service = ApplicationManager.getApplication().getServiceIfCreated(BacklogService.class);
        if (service != null) service.cancel(new Scope(repository, groupId));
    }

    /** Called only after the confirmed Done flow successfully forgets a session, never for a process exit. */
    public static void sessionDone(ManagedSessionId session) {
        var app = ApplicationManager.getApplication();
        if (app == null || app.isDisposeInProgress() || app.isDisposed()) return;
        BacklogService service = app.getServiceIfCreated(BacklogService.class);
        if (service != null) service.later(() -> service.confirmedDone(session));
    }

    boolean active(Scope scope) { return batches.containsKey(scope); }

    void start(Project project, SharedProject repo, Path root, JiraGroup group) {
        Scope scope = new Scope(repo.id(), group == null ? null : group.id());
        if (disposed || project.isDisposed() || repo.isRemote() || active(scope)) return;
        Batch batch = new Batch(scope, project, group == null ? "GitHub Issues" : group.name());
        batches.put(scope, batch);
        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Preparing issue backlog…", true) {
            @Override public void run(@NotNull ProgressIndicator indicator) {
                batch.progress = indicator;
                try {
                    if (batch.closed) return;
                    BacklogSources.Snapshot snapshot = BacklogSources.load(repo, root, group);
                    indicator.checkCanceled();
                    if (batch.closed) return;
                    Inputs inputs = snapshot.issues().isEmpty() ? null
                            : TaskLauncher.resolveInputs(project, Optional.of(root), Optional.empty(), Optional.empty());
                    later(() -> {
                        if (indicator.isCanceled()) close(batch);
                        else offer(batch, snapshot, inputs);
                    });
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    later(() -> close(batch));
                } catch (ProcessCanceledException e) {
                    later(() -> close(batch));
                    throw e;
                } catch (ExecutionException | TimeoutException | RuntimeException e) {
                    later(() -> preparationFailed(batch, e));
                } finally {
                    batch.progress = null;
                }
            }

            @Override public void onCancel() {
                if (batch.run == null) close(batch);
            }
        });
    }

    void cancel(Scope scope) {
        Batch batch = batches.get(scope);
        if (batch == null) return;
        int queued = batch.run == null ? 0 : batch.run.queued();
        close(batch);
        notice(batch, "Backlog canceled", queued + " queued issue(s) will not launch. "
                + "Sessions already handed to the launcher are left alone.", NotificationType.INFORMATION);
    }

    private void offer(Batch batch, BacklogSources.Snapshot snapshot, Inputs inputs) {
        if (!current(batch)) return;
        if (snapshot.issues().isEmpty()) {
            close(batch);
            notice(batch, TITLE, "No issues labeled 'triaged' were found.", NotificationType.INFORMATION);
            return;
        }
        if (inputs == null || inputs.project().isRemote()) {
            preparationFailed(batch, new IllegalStateException("Issue backlog requires a local checkout"));
            return;
        }
        batch.agent = BacklogLauncher.codingAgent(inputs.preselected(), inputs.agents()).orElse(null);
        if (batch.agent == null) {
            preparationFailed(batch, new IllegalStateException("No coding agent is available for implementation"));
            return;
        }
        batch.inputs = inputs;
        Predicate<BacklogIssue> existing = knownSessions(batch);
        List<BacklogIssue> eligible = snapshot.issues().stream()
                .filter(issue -> !snapshot.linkedToPr().test(issue) && !dispatch.claimed(issue) && !existing.test(issue))
                .toList();
        if (eligible.isEmpty()) {
            close(batch);
            notice(batch, TITLE, "All triaged issues found already have an implementation session or a linked open PR.",
                    NotificationType.INFORMATION);
            return;
        }
        BacklogParallelismDialog dialog = new BacklogParallelismDialog(batch.project,
                inputs.repoName() + " · " + batch.name, eligible.size(), snapshot.warning());
        if (!dialog.showAndGet() || !current(batch)) {
            close(batch);
            return;
        }
        int parallelism = dialog.parallelism();
        batch.run = new Run<>(eligible, parallelism);
        notice(batch, "Backlog started", eligible.size() + " issue(s), up to " + parallelism
                + " sessions at once. Confirm Done on a session to free its slot.", NotificationType.INFORMATION);
        drain(batch);
    }

    private void drain(Batch batch) {
        if (!current(batch)) return;
        Predicate<BacklogIssue> existing = knownSessions(batch);
        Attempt<BacklogIssue, ManagedSessionId> attempt;
        while ((attempt = dispatch.next(batch.run, existing)) != null) {
            launch(batch, attempt);
        }
        if (batch.run.finished()) {
            close(batch);
            notice(batch, "Backlog finished", batch.run.done() + " marked done, " + batch.run.skipped()
                    + " skipped because work was already in progress, " + batch.run.failures() + " failed to launch.",
                    batch.run.failures() == 0 ? NotificationType.INFORMATION : NotificationType.WARNING);
        }
    }

    private Predicate<BacklogIssue> knownSessions(Batch batch) {
        return BacklogIssue.knownSessions(DrydockPluginService.getInstance().stateStore().state(),
                batch.inputs.project().root(), TaskMirroring::mirrorsOfSession);
    }

    private void launch(Batch batch, Attempt<BacklogIssue, ManagedSessionId> attempt) {
        try {
            BacklogLauncher.launch(batch.project, batch.inputs, batch.agent, attempt.issue, batch.launchOrder,
                    new PreparedSessionCallback() {
                        @Override public void prepared(ManagedAgentSession session) {
                            attempt.prepared(session.id());
                        }
                    }).whenComplete((session, failure) -> later(() -> launchSettled(batch, attempt, session, failure)));
        } catch (RuntimeException e) {
            later(() -> launchSettled(batch, attempt, null, e));
        }
    }

    private void launchSettled(Batch batch, Attempt<BacklogIssue, ManagedSessionId> attempt,
                               ManagedAgentSession session, Throwable failure) {
        if (failure == null) {
            dispatch.launched(attempt, session.id());
        } else {
            dispatch.launchFailed(attempt);
            LOG.warn("Backlog could not launch " + attempt.issue.reference(), failure);
            notice(batch, "Backlog launch failed", attempt.issue.reference() + ": " + message(failure),
                    NotificationType.WARNING);
        }
        drain(batch);
    }

    private void confirmedDone(ManagedSessionId session) {
        Run<BacklogIssue, ManagedSessionId> run = dispatch.sessionDone(session);
        if (run != null) {
            batches.values().stream().filter(batch -> batch.run == run).findFirst().ifPresent(this::drain);
        }
    }

    private void preparationFailed(Batch batch, Throwable failure) {
        if (!current(batch)) return;
        close(batch);
        LOG.warn("Could not prepare issue backlog", failure);
        notice(batch, TITLE, "Could not prepare backlog: " + message(failure), NotificationType.WARNING);
    }

    private boolean current(Batch batch) {
        return !disposed && !batch.project.isDisposed() && batches.get(batch.scope) == batch;
    }

    private void close(Batch batch) {
        if (!batches.remove(batch.scope, batch)) return;
        batch.closed = true;
        ProgressIndicator progress = batch.progress;
        if (progress != null) progress.cancel();
        if (batch.run != null) dispatch.cancel(batch.run);
    }

    private void later(Runnable action) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (!disposed) action.run();
        }, ModalityState.nonModal());
    }

    private static void notice(Batch batch, String title, String text, NotificationType type) {
        if (!batch.project.isDisposed()) {
            NotificationGroupManager.getInstance().getNotificationGroup(BatchTriageService.NOTIFICATION_GROUP)
                    .createNotification(title + " — " + batch.name, text, type).notify(batch.project);
        }
    }

    private static String message(Throwable error) {
        while ((error instanceof CompletionException || error instanceof ExecutionException)
                && error.getCause() != null) error = error.getCause();
        return error.getMessage() == null ? error.toString() : error.getMessage();
    }

    @Override public void dispose() { disposed = true; }

    private static final class Batch {
        final Scope scope;
        final Project project;
        final String name;
        volatile ProgressIndicator progress;
        volatile boolean closed;
        final BacklogLaunchOrder launchOrder = new BacklogLaunchOrder(
                action -> ApplicationManager.getApplication().invokeLater(action, ModalityState.nonModal()));
        AgentKind agent;
        Inputs inputs;
        Run<BacklogIssue, ManagedSessionId> run;

        Batch(Scope scope, Project project, String name) {
            this.scope = scope;
            this.project = project;
            this.name = name;
        }
    }
}
