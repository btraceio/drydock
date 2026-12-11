package app.drydock.intellij.tasks;

import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryCatalog;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.agent.AgentConsoles;
import app.drydock.intellij.agent.AgentExecutionRegistry;

import com.intellij.ide.impl.ProjectUtil;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.ui.Messages;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Where activating a task lands it. The default gesture — double-click,
 * Enter, the inbox's row — is {@link #switchTo}: the window that already
 * shows the session is raised, never emptied. A running console stays in
 * its host window ({@link AgentConsoles#showExisting}'s RAISE_HOST) and
 * attaches here only when no window shows it; an idle session's tab shows
 * in the window open on its worktree — the window it was given — else
 * here, with <b>no agent started</b> — starting again stays an explicit
 * Resume. The explicit bring-here jump is the menu's own entry
 * ({@link #showHere}); the move-to-own-worktree-window jump is
 * {@code AgentConsoles#jumpToOwnWindow}; {@link #openOwnWindow} serves
 * Resume in Its Own Window, which must run its resume inside the window
 * it just raised or opened.
 */
public final class TaskNavigator {

    private TaskNavigator() {
    }

    /**
     * The window a task lives in: the one showing its agent, else the one
     * opened on the task's working directory. Pure; {@code canonicalBase}
     * gives a window's canonical project directory.
     */
    static <W> Optional<W> windowFor(List<W> windows, Optional<W> showing,
                                     Function<W, Optional<Path>> canonicalBase, Path canonicalWorkingDirectory) {
        Optional<W> owner = showing.filter(windows::contains);
        if (owner.isPresent()) {
            return owner;
        }
        return RaiseOrOpenWindow.findOpenWindow(windows, canonicalBase, canonicalWorkingDirectory);
    }

    /**
     * Pure: the window an idle session's activation goes to — a window open
     * on its worktree, other than {@code current} (that one shows the tab
     * itself). The default gesture's answer; never opens a window.
     */
    static <W> Optional<W> idleWindowFor(List<W> windows, Function<W, Optional<Path>> canonicalBase,
                                          Path canonicalWorkingDirectory, W current) {
        return windowFor(windows, Optional.empty(), canonicalBase, canonicalWorkingDirectory)
                .filter(window -> !window.equals(current));
    }

    /**
     * What to tell the user instead of showing anything, when the task's
     * folder is gone (a worktree removed outside Drydock). Pure.
     */
    static Optional<String> missingFolderMessage(boolean folderExists, String taskName,
                                                 Path directory) {
        if (folderExists) {
            return Optional.empty();
        }
        return Optional.of("The folder of \"" + taskName + "\" is gone: " + directory
                + ". Use Done with This Session… to forget it.");
    }

    /**
     * EDT. Switches to the session {@code id} names, as the catalog has it
     * now — the babysitting jumps' target, which is the other side of a
     * pairing rather than the row the user is on. A session no longer in the
     * catalog says so instead. Memory-only read of the state snapshot.
     */
    public static void switchTo(Project current, ManagedSessionId id) {
        Optional<ManagedAgentSession> session = DrydockPluginService.getInstance().stateStore().state().sessions()
                .stream()
                .filter(candidate -> candidate.id().equals(id))
                .findFirst();
        if (session.isEmpty()) {
            Messages.showInfoMessage(current, "That session is no longer in Drydock.", "Drydock");
            return;
        }
        switchTo(current, session.get());
    }

    /**
     * Activates {@code session} in the window the ask came from, raising the
     * window that already shows it instead of taking the session from it. A
     * running console is never pulled out of its host window; an idle
     * session's tab shows in its worktree's window when one is open. Either
     * way nothing starts — starting again stays an explicit Resume. Resolving
     * the folder and window touches the disk (canonical paths), so it runs
     * on the plugin's executor; the show happens on the EDT, re-derived from
     * the registry's live answer. A null or disposed {@code current} (a
     * balloon with no focused window) falls back to {@link #openOwnWindow}.
     */
    public static void switchTo(Project current, ManagedAgentSession session) {
        if (current == null || current.isDisposed()) {
            openOwnWindow(session, target -> { });
            return;
        }
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        plugin.executor().execute(() -> {
            Path directory = RepositoryCatalog.canonicalize(session.workingDirectory());
            boolean folderExists = Files.isDirectory(directory);
            List<Project> open = Arrays.stream(ProjectManager.getInstance().getOpenProjects())
                    .filter(project -> !project.isDisposed())
                    .toList();
            Optional<Project> idleWindow = idleWindowFor(open,
                    project -> Optional.ofNullable(project.getBasePath())
                            .map(base -> RepositoryCatalog.canonicalize(Path.of(base))),
                    directory, current);
            ApplicationManager.getApplication().invokeLater(() -> {
                if (current.isDisposed()) {
                    return;
                }
                missingFolderMessage(folderExists, session.displayName(), directory)
                        .ifPresent(message -> Messages.showInfoMessage(current, message, "Drydock"));
                if (!folderExists) {
                    return;
                }
                // The race rule: the branch is the registry's answer NOW, not
                // the one the executor captured — an agent that started
                // while the window was resolved takes the running path, and
                // one that ended shows here with nothing started.
                if (AgentExecutionRegistry.getInstance().isRunning(session.id())) {
                    // A running console is raised in the window that shows
                    // it, never moved; with no window showing it, it
                    // attaches here. One that ended in between shows its
                    // stopped tab here, nothing started.
                    if (AgentConsoles.showExisting(current, session.id()) == AgentConsoles.ShowOutcome.ENDED) {
                        AgentConsoles.show(current, session.id());
                    }
                    return;
                }
                // An idle session's tab shows in its worktree's window when
                // one is open; else here. The session is never started.
                Optional<Project> window = idleWindow.filter(project -> !project.isDisposed());
                if (window.isPresent()) {
                    Project target = window.get();
                    ProjectUtil.focusProjectWindow(target, true);
                    AgentConsoles.show(target, session.id());
                    AgentConsoles.focusConsole(target, session.id());
                } else {
                    AgentConsoles.show(current, session.id());
                }
            }, ModalityState.nonModal());
        });
    }

    /**
     * Brings {@code session} to {@code current}, the window the ask came
     * from — the menu's explicit bring-here entry, not the default gesture.
     * A running console moves here from whichever window hosted it
     * ({@link AgentConsoles#showHere}: that window's tab closes, history is
     * replayed); an idle session's tab shows here with <b>no agent
     * started</b>. Resolving the folder touches the disk (canonical paths),
     * so it runs on the plugin's executor; the show happens on the EDT,
     * branching on the registry's live answer. A null or disposed
     * {@code current} falls back to {@link #openOwnWindow}.
     */
    public static void showHere(Project current, ManagedAgentSession session) {
        if (current == null || current.isDisposed()) {
            openOwnWindow(session, target -> { });
            return;
        }
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        plugin.executor().execute(() -> {
            Path directory = RepositoryCatalog.canonicalize(session.workingDirectory());
            boolean folderExists = Files.isDirectory(directory);
            ApplicationManager.getApplication().invokeLater(() -> {
                if (current.isDisposed()) {
                    return;
                }
                missingFolderMessage(folderExists, session.displayName(), directory)
                        .ifPresent(message -> Messages.showInfoMessage(current, message, "Drydock"));
                if (!folderExists) {
                    return;
                }
                if (AgentExecutionRegistry.getInstance().isRunning(session.id())) {
                    AgentConsoles.showHere(current, session.id());
                    // The end race switchTo's ENDED fallback covers: the
                    // execution can end between the check and the move, and
                    // a move with nothing to move silently no-ops — the
                    // stopped tab shows instead, so the click never shows
                    // nothing.
                    if (!AgentExecutionRegistry.getInstance().isRunning(session.id())) {
                        AgentConsoles.show(current, session.id());
                    }
                } else {
                    AgentConsoles.show(current, session.id());
                }
            }, ModalityState.nonModal());
        });
    }

    /**
     * Opens or raises the task's own window — the window showing its agent,
     * else the one on its working directory — shows the tab there with no
     * agent started, then runs {@code then} with that window, on the EDT.
     * Resume in Its Own Window's path: the resume must land in the window
     * this opened. Resolving the window touches the disk (canonical paths),
     * so it runs on the plugin's executor.
     */
    public static void openOwnWindow(ManagedAgentSession session, Consumer<Project> then) {
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        plugin.executor().execute(() -> {
            Path directory = RepositoryCatalog.canonicalize(session.workingDirectory());
            List<Project> open = Arrays.stream(ProjectManager.getInstance().getOpenProjects())
                    .filter(project -> !project.isDisposed())
                    .toList();
            Optional<Project> window = windowFor(open, AgentExecutionRegistry.getInstance().host(session.id()),
                    project -> Optional.ofNullable(project.getBasePath())
                            .map(base -> RepositoryCatalog.canonicalize(Path.of(base))),
                    directory);
            Optional<String> gone = missingFolderMessage(Files.isDirectory(directory),
                    session.displayName(), directory);
            ApplicationManager.getApplication().invokeLater(() -> {
                if (gone.isPresent()) {
                    Messages.showInfoMessage(gone.get(), "Drydock");
                    return;
                }
                Project target = window.filter(project -> !project.isDisposed())
                        .orElseGet(() -> TaskWindows.openAsProject(directory));
                if (target == null || target.isDisposed()) {
                    return;
                }
                ProjectUtil.focusProjectWindow(target, true);
                AgentConsoles.show(target, session.id());
                AgentConsoles.focusConsole(target, session.id());
                then.accept(target);
            }, ModalityState.nonModal());
        });
    }
}
