package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SessionWorkspace;
import app.drydock.domain.WorkspaceBoxBinding;
import app.drydock.intellij.review.ReviewTabOpener;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The remote session row's reveal-only "Open in Review Workbench" entry (AC-43/AC-45 UI half). */
class TaskTreeRemoteRevealTest {

    private static TaskNode.TaskRow row(boolean remote, boolean running) {
        ManagedAgentSession local = new ManagedAgentSession.Builder(ManagedSessionId.newId(), RepositoryId.newId(),
                "Fix login", AgentBinding.unlaunched(AgentKind.PI, SessionMode.WRITES),
                SessionWorkspace.inRepository(Path.of("/wt/task").toAbsolutePath()), Instant.EPOCH)
                .status(SessionStatus.INACTIVE).build();
        ManagedAgentSession session = remote
                ? local.toBuilder().workspaceBox(Optional.of(
                        new WorkspaceBoxBinding("drydock-box", "/home/user/repo"))).build()
                : local;
        return new TaskNode.TaskRow(session, Optional.empty(), running, Optional.empty(),
                running ? new TaskPlacement.ThisWindow() : new TaskPlacement.Idle(true), false, false);
    }

    private static final TaskMenu.MenuFacts FACTS = new TaskMenu.MenuFacts(false, false);

    @Test
    void aRemoteRowOffersTheWorkbenchBesideItsAgentsWorkNeverAfterDone() {
        for (TaskNode.TaskRow row : List.of(row(true, true), row(true, false))) {
            List<List<TaskMenu.Item>> menu = TaskMenu.sections(row, List.of(), FACTS);
            assertTrue(menu.get(1).contains(TaskMenu.Item.OPEN_REMOTE_WORKBENCH),
                    "the agent's section carries the remote workbench entry");
            List<TaskMenu.Item> closing = menu.get(menu.size() - 1);
            assertEquals(TaskMenu.Item.DONE_WITH_TASK, closing.get(closing.size() - 1),
                    "destructive cleanup still closes the menu");
        }
        assertEquals("Open in Review Workbench", TaskActions.taskActions()
                .get(TaskMenu.Item.OPEN_REMOTE_WORKBENCH).getTemplatePresentation().getText());
        assertTrue(TaskActions.MENU_ONLY.contains(TaskMenu.Item.OPEN_REMOTE_WORKBENCH),
                "a remote-only entry is no toolbar button");
    }

    @Test
    void aLocalRowHasNoRemoteEntry() {
        for (TaskNode.TaskRow row : List.of(row(false, true), row(false, false))) {
            assertTrue(TaskMenu.sections(row, List.of(), FACTS).stream()
                    .noneMatch(section -> section.contains(TaskMenu.Item.OPEN_REMOTE_WORKBENCH)));
        }
        assertFalse(TaskActions.remoteSession(row(false, false)));
    }

    @Test
    void revealDelegatesOnceWithTheSessionIdentityAndASafeLabel() {
        TaskNode.TaskRow row = row(true, true);
        List<ReviewTabOpener.RemoteContext> opened = new ArrayList<>();

        TaskActions.revealRemote(row, opened::add);

        assertEquals(1, opened.size());
        assertEquals(row.session().id(), opened.get(0).session());
        assertEquals("Remote workspace drydock-box \u00b7 local changes", opened.get(0).label());
        assertFalse(opened.get(0).label().contains("/home/user"), "no path in the label");
    }

    @Test
    void aDetachedRemoteRowRevealsWithoutAnyConsole() {
        List<ReviewTabOpener.RemoteContext> opened = new ArrayList<>();

        TaskActions.revealRemote(row(true, false), opened::add);

        assertEquals(1, opened.size(), "an idle/detached remote session reveals; nothing needs an attached console");
    }

    @Test
    void aLocalRowNeverReveals() {
        List<ReviewTabOpener.RemoteContext> opened = new ArrayList<>();

        TaskActions.revealRemote(row(false, true), opened::add);

        assertTrue(opened.isEmpty());
    }

    @Test
    void theTreePanelDoesNotGrowBeyondItsBaseline() throws IOException {
        Path panel = Path.of("src/platform/java/app/drydock/intellij/tasks/TaskTreePanel.java");

        // The panel is a reviewability budget (per-source cap discipline): every
        // feature that grows it bumps this baseline deliberately, never silently.
        // 3,080 / 152,900: the rebuild pass log (event→apply reaction/queue and
        // the gather's phase split, the sluggishness investigation's standing
        // diagnostic) on top of the Projects header's stale-worktrees quick
        // drop, the Branches/Worktrees decoupling, the plugin-version footer
        // hook, the bulk-mirror menu (#183) and the backlog rows (#180).
        assertTrue(Files.readAllLines(panel).size() <= 3_080, "line baseline 3,080");
        assertTrue(Files.size(panel) <= 152_900, "byte baseline 152,900");
    }
}
