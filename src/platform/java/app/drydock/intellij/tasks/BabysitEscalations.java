package app.drydock.intellij.tasks;

import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitState;
import app.drydock.babysit.Escalation;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.DrydockSessionsListener;
import app.drydock.intellij.agent.AgentExecutionRegistry;
import app.drydock.intellij.session.BabysitMonitorService;
import app.drydock.intellij.session.BabysitMonitorService.EscalationHandoff;

import com.intellij.notification.Notification;
import com.intellij.notification.NotificationAction;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.util.text.StringUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * "PR #12 needs you: …": the balloon raised when a babysitter escalates to
 * the session it watches, with a Show Session action that switches to the
 * watched session's console, a Send Now that hands the escalation to that
 * session's agent at once, and a Dismiss that resolves it undelivered. The
 * monitor delivers an escalation by itself as soon as the watched agent is
 * idle ({@link BabysitMonitorService}), so the balloon is the human's view
 * of it and the two actions are overrides -- which is also why an
 * escalation the monitor already delivered raises none. An application
 * listener on {@link
 * DrydockSessionsListener#TOPIC}, which the escalation write publishes: each
 * event re-reads the state and diffs its unresolved escalations against an
 * application-wide claim set, so one escalation raises one balloon however
 * many times the (payload-less) event replays and however many windows are
 * open -- the {@link PullRequestDoneOffers} claim shape.
 *
 * <p>Only escalations of an ACTIVE engagement are due (a stopped one's are
 * history, and its watched row no longer wears the badge), and per watched
 * session only the latest is raised: every due escalation of that
 * engagement is claimed with it, so a burst is one balloon. The claims are
 * not persisted: after a restart, an engagement's still-unresolved latest
 * escalation is raised once more, by the scan the plugin runs once its
 * initialization completed ({@link #scan}) -- the same "still waiting for
 * you" a restart gives a PR Done offer.</p>
 */
public final class BabysitEscalations implements DrydockSessionsListener {

    static final String GROUP = "Drydock babysitting";

    /** How much of the message the balloon's title carries. */
    static final int TITLE_SUMMARY_LIMIT = 60;

    /** Escalation ids already raised (or folded into a raised one) in this IDE run, across every window. */
    private static final Set<UUID> CLAIMED = ConcurrentHashMap.newKeySet();

    /**
     * One balloon: the latest due escalation of one engagement, its watched
     * session's name as it is now, and every due escalation id it stands
     * for.
     */
    record Due(Escalation escalation, String watchedName, List<UUID> covers) {
        Due {
            Objects.requireNonNull(escalation, "escalation");
            Objects.requireNonNull(watchedName, "watchedName");
            covers = List.copyOf(covers);
        }
    }

    /**
     * Pure. The balloons due for {@code state}: per active pairing whose
     * watched session still has a row, its latest unresolved escalation
     * that is not in {@code claimed}, covering every unclaimed unresolved
     * escalation of that pairing. In pairing order.
     */
    static List<Due> due(ApplicationState state, Set<UUID> claimed) {
        List<Due> due = new ArrayList<>();
        for (BabysitPairing pairing : state.pairings()) {
            if (pairing.state() == BabysitState.STOPPED) {
                continue;
            }
            Optional<ManagedAgentSession> watched = state.sessions().stream()
                    .filter(session -> session.id().equals(pairing.watchedId()))
                    .findFirst();
            if (watched.isEmpty()) {
                continue;
            }
            Escalation latest = null;
            List<UUID> covers = new ArrayList<>();
            for (Escalation escalation : state.escalations()) {
                if (!escalation.resolved() && !claimed.contains(escalation.id())
                        && escalation.babysitterId().equals(pairing.babysitterId())
                        && escalation.watchedId().equals(pairing.watchedId())
                        && escalation.prNumber() == pairing.prNumber()) {
                    latest = escalation;
                    covers.add(escalation.id());
                }
            }
            if (latest != null) {
                due.add(new Due(latest, watched.get().displayName(), covers));
            }
        }
        return due;
    }

    /**
     * The balloons due now, each claimed atomically so a concurrent event
     * cannot raise the same one: a balloon is raised only by the caller
     * whose claim of its latest escalation won. Any thread; no I/O.
     */
    static List<Due> claim(ApplicationState state) {
        List<Due> claimed = new ArrayList<>();
        for (Due due : due(state, CLAIMED)) {
            if (CLAIMED.add(due.escalation().id())) {
                CLAIMED.addAll(due.covers());
                claimed.add(due);
            }
        }
        return claimed;
    }

    /** Pure. The balloon title: {@code PR #12 needs you: <the message, short>}. */
    static String title(Due due) {
        return "PR #" + due.escalation().prNumber() + " needs you: "
                + StringUtil.escapeXmlEntities(SessionBabysit.summary(due.escalation().message(),
                TITLE_SUMMARY_LIMIT));
    }

    /** Pure. The balloon body (HTML, every agent- or user-written part escaped). */
    static String content(Due due) {
        String more = due.covers().size() > 1 ? " (" + (due.covers().size() - 1) + " earlier, also unresolved)" : "";
        return "The babysitter of " + StringUtil.escapeXmlEntities(due.watchedName()) + " escalated: "
                + StringUtil.escapeXmlEntities(SessionBabysit.summary(due.escalation().message())) + more
                + "<br>Drydock hands it to the session as soon as its agent is idle.";
    }

    /** Pure. What a Send Now came to, for the result balloon; {@code name} is the watched session's. */
    static String handoffText(String name, EscalationHandoff outcome) {
        String session = StringUtil.escapeXmlEntities(name);
        return switch (outcome) {
            case EscalationHandoff.Delivered delivered -> delivered.count() == 1
                    ? "The escalation was handed to " + session + "."
                    : delivered.count() + " escalations were handed to " + session + ".";
            case EscalationHandoff.Waiting waiting -> session + " is not idle at its prompt (its agent is busy,"
                    + " starting or stopped). Drydock hands the escalation over as soon as it is.";
            case EscalationHandoff.Nothing nothing -> "No escalation is open for " + session
                    + " any more; it was already handed over or dismissed.";
            case EscalationHandoff.Failed failed -> "The escalation could not be handed to " + session + ": "
                    + StringUtil.escapeXmlEntities(SessionBabysit.summary(failed.message()))
                    + ". Drydock keeps trying.";
        };
    }

    /** Pure. The severity of {@link #handoffText}'s balloon. */
    static NotificationType handoffSeverity(EscalationHandoff outcome) {
        return switch (outcome) {
            case EscalationHandoff.Delivered delivered -> NotificationType.INFORMATION;
            case EscalationHandoff.Nothing nothing -> NotificationType.INFORMATION;
            case EscalationHandoff.Waiting waiting -> NotificationType.WARNING;
            case EscalationHandoff.Failed failed -> NotificationType.ERROR;
        };
    }

    /**
     * EDT. The human's Send Now for {@code watched}, from the balloon or the
     * session's strip: a progress balloon at once, the hand-off on the
     * plugin executor (it writes a file and a PTY), then the progress
     * balloon is expired -- on every path -- and the outcome is reported.
     */
    public static void sendNow(Project project, ManagedSessionId watched) {
        String name = nameOf(watched);
        act(project, "Handing the escalation to " + StringUtil.escapeXmlEntities(name) + "…",
                monitor -> {
                    EscalationHandoff outcome = monitor.sendEscalationsOf(watched);
                    return () -> report(project, handoffText(name, outcome), handoffSeverity(outcome));
                });
    }

    /** EDT. The human's Dismiss for {@code watched}: its open escalations are resolved undelivered. */
    public static void dismiss(Project project, ManagedSessionId watched) {
        String name = nameOf(watched);
        act(project, "Dismissing the escalation for " + StringUtil.escapeXmlEntities(name) + "…",
                monitor -> {
                    int dismissed = monitor.dismissEscalationsOf(watched);
                    // A dismissal that changed something shows on the row and the strip; only a no-op needs words.
                    return dismissed > 0 ? () -> { } : () -> report(project,
                            handoffText(name, new EscalationHandoff.Nothing()), NotificationType.INFORMATION);
                });
    }

    /** One blocking escalation step against the running monitor; answers what to do on the EDT afterwards. */
    @FunctionalInterface
    private interface Step {
        Runnable run(BabysitMonitorService monitor);
    }

    private static void act(Project project, String progressText, Step step) {
        BabysitMonitorService monitor = DrydockPluginService.babysitMonitorOrNull();
        if (monitor == null) {
            report(project, "Babysitting is not running in this IDE; nothing was done.", NotificationType.WARNING);
            return;
        }
        Notification progress = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
                .createNotification(progressText, NotificationType.INFORMATION);
        progress.notify(project);
        Supplier<Runnable> work = () -> step.run(monitor);
        CompletableFuture<Runnable> done;
        try {
            done = CompletableFuture.supplyAsync(work, DrydockPluginService.getInstance().executor());
        } catch (RuntimeException e) {
            done = CompletableFuture.failedFuture(e);
        }
        done.whenComplete((after, failure) -> ApplicationManager.getApplication().invokeLater(() -> {
            progress.expire();
            if (failure != null) {
                report(project, "The escalation step failed: "
                        + StringUtil.escapeXmlEntities(String.valueOf(failure.getMessage())), NotificationType.ERROR);
            } else {
                after.run();
            }
        }, ModalityState.nonModal()));
    }

    private static void report(Project project, String html, NotificationType type) {
        if (project != null && project.isDisposed()) {
            return;
        }
        NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
                .createNotification(html, type).notify(project);
    }

    /** The watched session's name as it is now; a placeholder once its row is gone. */
    private static String nameOf(ManagedSessionId watched) {
        return DrydockPluginService.getInstance().stateStore().state().sessions().stream()
                .filter(session -> session.id().equals(watched))
                .map(ManagedAgentSession::displayName)
                .findFirst().orElse("the session");
    }

    @Override
    public void sessionsChanged() {
        scan(DrydockPluginService.getInstance());
    }

    /**
     * Raises the balloons due now. On every change event, and once by the
     * plugin right after its initialization completed -- the store exists
     * only then, so an event from inside the init (the monitor's restore,
     * the re-attach) is dropped, and a restored escalation would otherwise
     * wait for an event that may never come. Any thread; no I/O.
     */
    public static void scan(DrydockPluginService plugin) {
        if (plugin == null || !plugin.initialization().isDone()
                || plugin.initialization().isCompletedExceptionally()) {
            return;
        }
        List<Due> raised = claim(plugin.stateStore().state());
        if (raised.isEmpty()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> raised.forEach(due ->
                notify(windowFor(due.escalation()), due)), ModalityState.nonModal());
    }

    /**
     * EDT. The window to raise the balloon in: the one showing the watched
     * session's agent, else the babysitter's, else any open one; null (the
     * IDE's own frame) when none is open.
     */
    private static Project windowFor(Escalation escalation) {
        AgentExecutionRegistry executions = AgentExecutionRegistry.getInstance();
        return executions.host(escalation.watchedId())
                .or(() -> executions.host(escalation.babysitterId()))
                .filter(project -> !project.isDisposed())
                .or(() -> Arrays.stream(ProjectManager.getInstance().getOpenProjects())
                        .filter(project -> !project.isDisposed())
                        .findFirst())
                .orElse(null);
    }

    /**
     * EDT. Raises {@code due}'s balloon; Show Session switches to the watched
     * session, Send Now and Dismiss are {@link #sendNow} and {@link #dismiss}.
     */
    static void notify(Project project, Due due) {
        ManagedSessionId watched = due.escalation().watchedId();
        Notification balloon = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
                .createNotification(title(due), content(due), NotificationType.WARNING);
        balloon.addAction(NotificationAction.createSimpleExpiring("Show Session",
                () -> TaskNavigator.switchTo(project, watched)));
        balloon.addAction(NotificationAction.createSimpleExpiring("Send Now", () -> sendNow(project, watched)));
        balloon.addAction(NotificationAction.createSimpleExpiring("Dismiss", () -> dismiss(project, watched)));
        balloon.notify(project);
    }
}
