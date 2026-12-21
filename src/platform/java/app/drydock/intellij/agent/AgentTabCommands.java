package app.drydock.intellij.agent;

import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.tasks.SessionBabysit;

import com.intellij.icons.AllIcons;
import com.intellij.ide.DataManager;
import com.intellij.openapi.actionSystem.ActionPlaces;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.PlatformDataKeys;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;

import javax.swing.Icon;

import java.awt.Component;

import java.util.Optional;
import java.util.function.Function;

/**
 * The agent tab's target resolution and pure presentation decisions — the
 * half of the tab header and popup commands that has no side effects.
 *
 * <p>Every command surface for a console tab must answer two questions the
 * same way: <em>which</em> session a click belongs to (the file the event's
 * data context carries — the clicked tab's own, never the selected editor's,
 * which is exactly what A7 exists for) and <em>what</em> the command looks
 * like in that state. The decisions are pure functions of a
 * {@link SessionCommands.State} snapshot that T13's actions apply. All of
 * it is memory-only and O(1): the session lookup goes through the tab
 * presentation's bounded catalog index, and the known-fact lookups examine
 * only the editors open on <em>this</em> file.</p>
 */
final class AgentTabCommands {

    private AgentTabCommands() {
    }

    /**
     * The session a tab command applies to: the clicked tab's own file and
     * session, with the project its editors live in. Never the selected
     * file's session (A7). The file is either a legacy {@link AgentConsoleFile}
     * (which names its session) or the canonical {@link SessionHostFile}
     * (which names none; its session is the project's last focused attached
     * pane).
     */
    record Target(Project project, VirtualFile file, ManagedAgentSession session) {

        /** The target session's id: the key the id-keyed fact reads take. */
        ManagedSessionId sessionId() {
            return session.id();
        }
    }

    /**
     * What a command's presentation shows. {@code visible} false means the
     * surface applies nothing else; T13 copies the remaining fields only
     * into a presentation it has already shown or hidden.
     */
    record Shown(boolean visible, boolean enabled, String text, String tooltip, Icon icon) {

        private static final Shown HIDDEN = new Shown(false, false, "", null, null);
    }

    /** Whether {@code place} is one of the two surfaces these commands serve. */
    static boolean placeSupported(String place) {
        return ActionPlaces.EDITOR_TAB.equals(place) || ActionPlaces.EDITOR_TAB_POPUP.equals(place);
    }

    /** Whether {@code place} is the tab's context popup, where a command shows its full text. */
    static boolean isPopup(String place) {
        return ActionPlaces.EDITOR_TAB_POPUP.equals(place);
    }

    /**
     * The target of the tab command in {@code e}: the file the event's data
     * context carries — the right-clicked tab's file in the popup, the label's
     * own file in the header — resolved to its session. A legacy console file
     * resolves to its own session. The canonical host file resolves to that
     * project's last focused attached pane, read from that project's own
     * controller only ({@link #tabSession}), so a canonical tab never targets
     * another window's pane, nor the globally selected editor. Empty for any
     * other place, any other file, a missing or disposed project, a canonical
     * file with no attached focused pane, or a session that is not (yet) in
     * the loaded catalog.
     */
    static Optional<Target> resolve(AnActionEvent e) {
        if (!placeSupported(e.getPlace())) {
            return Optional.empty();
        }
        VirtualFile file = e.getData(CommonDataKeys.VIRTUAL_FILE);
        if (!(file instanceof AgentConsoleFile) && !(file instanceof SessionHostFile)) {
            return Optional.empty();
        }
        Project project = resolveProject(e);
        if (project == null || project.isDisposed()) {
            return Optional.empty();
        }
        SessionHostController controller = SessionHostController.getInstance(project);
        ManagedAgentSession session = tabSession(file, controller.layout(), controller.ageTickRunning())
                .map(AgentConsoleTabPresentation::sessionById).orElse(null);
        if (session == null) {
            return Optional.empty();
        }
        return Optional.of(new Target(project, file, session));
    }

    /**
     * The session a session tab's {@code file} names, the one resolution
     * shared by the tab's commands and the host's tab-selection announcement:
     * a legacy {@link AgentConsoleFile} names its own session; the canonical
     * {@link SessionHostFile} names the window's last focused attached pane
     * ({@link #lastFocusedAttached(SessionHostController.Layout, boolean)}).
     * Empty for any other file (null included). Memory only; nothing is
     * selected, focused or acknowledged by asking.
     */
    static Optional<ManagedSessionId> tabSession(VirtualFile file, SessionHostController.Layout layout,
                                                 boolean attached) {
        if (file instanceof SessionHostFile) {
            return lastFocusedAttached(layout, attached);
        }
        if (file instanceof AgentConsoleFile console) {
            return Optional.of(console.sessionId());
        }
        return Optional.empty();
    }

    /**
     * The last intentionally activated session, only while the host's editor
     * is attached ({@code attached}: the controller holds its attachment
     * lease) and that session still sits in the primary or held slot — a
     * closed held pane or a released attachment is no target, and nothing
     * else is substituted for it.
     *
     * <p>A window that has just opened has activated nothing yet: the host
     * restores its remembered session into the primary slot passively, with
     * no current session. The tab then shows that one pane and no other, so
     * it is the target -- without this the tab's popup carried no session
     * command at all until something was activated, while the pane's own
     * strip offered every one of them. Hold moves that pane to the held
     * slot without activating it, and it is still the only pane: the target
     * all the same. Two panes with nothing activated (the model has no way
     * there: a second pane arrives by an intentional show) are two
     * candidates with nothing to say which was meant: no target.</p>
     */
    static Optional<ManagedSessionId> lastFocusedAttached(SessionHostController.Layout layout, boolean attached) {
        if (!attached) {
            return Optional.empty();
        }
        if (layout.current().isEmpty()) {
            return layout.primary().isPresent() && layout.held().isPresent()
                    ? Optional.empty()
                    : layout.primary().or(layout::held);
        }
        return layout.current().filter(id ->
                layout.primary().filter(id::equals).isPresent() || layout.held().filter(id::equals).isPresent());
    }

    /**
     * The project a tab command belongs to: the event's own project when the
     * context carries one (the tab-label buttons do — T1 proved the walk
     * from the button's data context to the tab hierarchy's project), else
     * the project of the component the event came from.
     * {@code ProjectUtil.getProjectForComponent} does not exist in this SDK,
     * so the component is resolved through the shared {@link DataManager}'s
     * data-context walk — the platform's own mechanism for component-derived
     * data.
     */
    private static Project resolveProject(AnActionEvent e) {
        Project project = e.getProject();
        if (project != null) {
            return project;
        }
        Component context = e.getData(PlatformDataKeys.CONTEXT_COMPONENT);
        if (context == null) {
            return null;
        }
        return DataManager.getInstance().getDataContext(context).getData(CommonDataKeys.PROJECT);
    }

    /**
     * The resumable fact for {@code id}: the window's {@link SessionHostController}
     * answer when it holds a resolved one, else empty — a cold caller falls
     * back to the strip's own rules through {@link SessionCommands#resumable}.
     * Memory-only; EDT.
     */
    static Optional<Boolean> knownResumable(Project project, ManagedSessionId id) {
        return knownResumable(controllerFacts(project), id);
    }

    /**
     * Whether {@code id}'s checkout is gone, as the window's controller knows
     * it; empty when it holds no resolved fact — the Changes command hides
     * itself rather than guessing.
     */
    static Optional<Boolean> knownCheckoutGone(Project project, ManagedSessionId id) {
        return knownCheckoutGone(controllerFacts(project), id);
    }

    static Optional<Boolean> knownResumable(Function<ManagedSessionId, Optional<SessionPaneFacts>> facts,
                                            ManagedSessionId id) {
        return resolvedFacts(facts, id).map(SessionPaneFacts::resumable);
    }

    static Optional<Boolean> knownCheckoutGone(Function<ManagedSessionId, Optional<SessionPaneFacts>> facts,
                                               ManagedSessionId id) {
        return resolvedFacts(facts, id).map(SessionPaneFacts::checkoutGone);
    }

    /**
     * Whether {@code id}'s repository's main checkout is a window other than
     * this one, as the window's controller knows it; empty when it holds no
     * resolved fact — the Main Project Window command hides itself rather
     * than guessing.
     */
    static Optional<Boolean> knownMainElsewhere(Project project, ManagedSessionId id) {
        return knownMainElsewhere(controllerFacts(project), id);
    }

    static Optional<Boolean> knownMainElsewhere(Function<ManagedSessionId, Optional<SessionPaneFacts>> facts,
                                                 ManagedSessionId id) {
        return resolvedFacts(facts, id).flatMap(SessionPaneFacts::mainCheckoutElsewhere);
    }

    /** Only a KNOWN answer is a fact; LOADING, FAILED, DELETED and UNKNOWN say nothing about the session. */
    static Optional<SessionPaneFacts> resolvedFacts(
            Function<ManagedSessionId, Optional<SessionPaneFacts>> facts, ManagedSessionId id) {
        return facts.apply(id).filter(known -> known.state() == SessionPaneFacts.State.KNOWN);
    }

    /** The window controller's facts; empty for a disposed project. Never starts a load. */
    static Function<ManagedSessionId, Optional<SessionPaneFacts>> controllerFacts(Project project) {
        return id -> project.isDisposed() ? Optional.empty()
                : SessionHostController.getInstance(project).facts(id);
    }

    /**
     * The window-scoped {@link SessionCommands.State} for a tab command's
     * target — the ONE state every tab surface computes: the session's
     * global facts plus whether <em>this</em> target's own window shows the
     * live execution ({@code AgentExecutionService} of the target's exact
     * project). A session that runs elsewhere — or with no window at all —
     * is detached here and offers Show agent (A6); a session this window
     * shows deactivates. Header and popup both read it through this one
     * helper, so no tab surface re-derives a second, globally scoped
     * snapshot behind the other's back (the global scope stays the task
     * tree's own).
     */
    static SessionCommands.State stateOf(Target target) {
        return SessionCommands.stateOf(target.session(),
                knownResumable(target.project(), target.sessionId()),
                AgentExecutionService.getInstance(target.project()).isRunning(target.session().id()));
    }

    // ---- decisions --------------------------------------------------------------
    //
    // A popup label is read among the editor tab's stock entries (Close,
    // Rename File…, Split Right), with no strip beside it to say what it
    // belongs to, so it names its verb and its object in full: "Show
    // Changes", "Rename Session…", "Done with This Session…". The header's
    // icons keep the short command labels as their tooltips.

    /**
     * Own-project window: offered only where the session is hosted from
     * another worktree (A8 — already in the owning project, there is nothing
     * to jump to); enabled unless an operation is in flight.
     */
    static Shown ownProject(boolean hosted, SessionCommands.State state, String name, boolean popup) {
        if (!hosted) {
            return Shown.HIDDEN;
        }
        return new Shown(true, SessionCommands.ownProjectEnabled(state),
                popup ? "Open in Own Project Window" : SessionCommands.Command.OWN_PROJECT.label(),
                "Open " + name + " in its own project window",
                SessionCommands.Command.OWN_PROJECT.icon());
    }

    /**
     * Main project window: own-project's inverse jump — offered where this
     * window is NOT the session's repository's main checkout (a worktree
     * window, or another project's window hosting the tab), hidden where it
     * is (nothing to open) or where no main checkout is registered (nothing
     * to raise). Popup only: the strip keeps its one window link. Enabled
     * unless an operation is in flight.
     */
    static Shown mainProject(Optional<Boolean> elsewhere, SessionCommands.State state, String name, boolean popup) {
        if (!popup || !elsewhere.orElse(false)) {
            return Shown.HIDDEN;
        }
        return new Shown(true, SessionCommands.mainProjectEnabled(state),
                "Open Main Project Window",
                "Open " + name + "'s repository in its main project window",
                SessionCommands.Command.MAIN_PROJECT.icon());
    }

    /**
     * The lifecycle command: the shared choice and icon, with the busy label
     * in text and tooltip while an operation is in flight. The same text in
     * both places; the header keeps it for accessibility.
     */
    static Shown lifecycle(SessionCommands.State state, String name, boolean popup) {
        SessionCommands.Lifecycle choice = SessionCommands.lifecycle(state);
        Optional<String> busy = SessionCommands.busyLabel(state);
        return new Shown(true, SessionCommands.lifecycleEnabled(state),
                busy.orElseGet(choice::label),
                busy.orElseGet(() -> choice.label() + " " + name),
                choice.icon());
    }

    /**
     * Changes, in the tab popup only, with the strip's own semantics
     * (AgentConsoleStrip's Changes link): a session, running or stopped,
     * whose checkout fact is known -- it is the way back to a closed review
     * workbench; a move in flight or a gone checkout disables it; an
     * unknown fact (no resolved editor) hides it rather than offering a
     * click that could resolve nothing. A hosted session's changes open in
     * its own project window.
     */
    static Shown changes(Optional<Boolean> checkoutGone, boolean hosted,
                         SessionCommands.State state, String name, boolean popup) {
        if (!popup || checkoutGone.isEmpty()) {
            return Shown.HIDDEN;
        }
        return new Shown(true, !state.moving() && !checkoutGone.get(),
                hosted ? "Show Changes in Own Project Window" : "Show Changes",
                "Show " + name + "'s changes"
                        + (hosted ? " in its own project window" : ""),
                SessionCommands.Command.CHANGES.icon());
    }

    /**
     * Transfer, in the tab popup only, with the strip's own rules: a running
     * session with a transfer available and none in flight, disabled while a
     * move is.
     */
    static Shown transfer(boolean available, SessionCommands.State state, String name, boolean popup) {
        if (!popup || !state.running() || state.transferring() || !available) {
            return Shown.HIDDEN;
        }
        return new Shown(true, !state.moving(),
                "Transfer to Another Agent…", null,
                SessionCommands.Command.TRANSFER.icon());
    }

    /** Rename, in the tab popup only; like the strip's title, never gated by an in-flight operation. */
    static Shown rename(SessionCommands.State state, String name, boolean popup) {
        if (!popup) {
            return Shown.HIDDEN;
        }
        return new Shown(true, true, "Rename Session…", null, null);
    }

    /**
     * The tab's session's part in a babysitting engagement, from the state
     * snapshot -- a memory-only scan of the (few) pairings. {@code resolve}
     * already proved the plugin initialized.
     */
    static Optional<SessionBabysit> babysitOf(Target target) {
        return SessionBabysit.of(DrydockPluginService.getInstance().stateStore().state(), target.session().id());
    }

    /**
     * The babysitting jump, in the tab popup only: a babysitter's tab goes
     * to the session it watches (its engagement on or stopped), a watched
     * session's tab to its babysitter. Never gated by an in-flight
     * operation: it starts nothing, it only switches windows and tabs.
     */
    static Shown babysit(Optional<SessionBabysit> part, String name, boolean popup) {
        if (!popup || part.isEmpty()) {
            return Shown.HIDDEN;
        }
        boolean babysitter = part.get().role() == SessionBabysit.Role.BABYSITTER;
        return new Shown(true, true,
                babysitter ? BABYSIT_WATCHED_LABEL : BABYSIT_BABYSITTER_LABEL,
                babysitter ? "Switch to the session " + name + " babysits"
                        : "Switch to the babysitter of " + name + "'s PR #" + part.get().pairing().prNumber(),
                babysitter ? AllIcons.Actions.Back : AllIcons.Actions.Forward);
    }

    /** The jump's two labels, shared with the strip's overflow menu. */
    static final String BABYSIT_WATCHED_LABEL = "Go to Watched Session";
    static final String BABYSIT_BABYSITTER_LABEL = "Go to Babysitter";

    /** Done: offered on every agent tab, header and popup, guarded by the busy rule. */
    static Shown done(SessionCommands.State state, String name, boolean popup) {
        return new Shown(true, SessionCommands.doneEnabled(state),
                popup ? "Done with This Session…" : SessionCommands.Command.DONE.label(),
                "Done with " + name + "…",
                SessionCommands.Command.DONE.icon());
    }
}
