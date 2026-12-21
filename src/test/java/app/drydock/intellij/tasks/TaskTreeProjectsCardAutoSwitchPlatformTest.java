package app.drydock.intellij.tasks;

import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.IsolatedCatalog;
import app.drydock.intellij.agent.AgentExecutionListener;
import app.drydock.domain.ManagedSessionId;
import app.drydock.projects.SharedProject;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.util.TimeoutUtil;

import javax.swing.JTree;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run landing in a window pulls that window's Drydock panel out of the
 * Projects view, and leaves every other window's panel alone: the panel
 * hears the registry's executionShown on the application bus, where the
 * event carries the window the console landed in — every launch path ends
 * with a console shown somewhere, so the one event covers them all.
 */
public class TaskTreeProjectsCardAutoSwitchPlatformTest extends BasePlatformTestCase {

    private static final long TREE_SECONDS = 20;
    private DrydockPluginService plugin;
    private Path repoRoot;
    private SharedProject registered;
    private TaskTreePanel panel;
    /** The second headless project standing in for another window, and its panel. */
    private Project other;
    private Path otherRoot;
    private TaskTreePanel otherPanel;

    @Override
    protected void setUp() throws Exception {
        IsolatedCatalog.assertSandboxed(); // before anything can touch the plugin (T14 discipline)
        super.setUp();
        plugin = DrydockPluginService.getInstance();
        try { plugin.initialization().get(60, TimeUnit.SECONDS); }
        catch (Exception e) { fail("Drydock initialization did not complete within 60 s: " + e); }
        Path root = plugin.taskService().root().toAbsolutePath().normalize();
        VfsRootAccess.allowRootAccess(getTestRootDisposable(), root.toString());
        repoRoot = Files.createTempDirectory("drydock-switch-plate");
        registered = plugin.sharedProjects().register(repoRoot, "switch-plate-" + System.nanoTime())
                .get(30, TimeUnit.SECONDS);
        panel = new TaskTreePanel(getProject());
        // Headless harness: the Swing layout cache would ask the panel's cell renderer
        // for the invisible root's null user object, which the renderer cannot answer
        // (a pre-existing production path); nothing paints, so the tree keeps no UI.
        panel.tree().setUI(null);
    }

    @Override
    protected void tearDown() throws Exception {
        if (otherPanel != null) { try { Disposer.dispose(otherPanel); } catch (RuntimeException e) { } }
        if (other != null && !other.isDisposed()) {
            try { ApplicationManager.getApplication().runWriteAction(() -> Disposer.dispose(other)); }
            catch (RuntimeException e) { }
        }
        if (panel != null) { try { Disposer.dispose(panel); } catch (RuntimeException e) { } }
        if (registered != null) {
            try { plugin.sharedProjects().remove(registered.id()).get(30, TimeUnit.SECONDS); }
            catch (Exception e) { }
        }
        deleteRecursively(otherRoot);
        deleteRecursively(repoRoot);
        super.tearDown();
    }

    /** Best-effort removal of a temp directory the test created; null when it never was. */
    private static void deleteRecursively(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> entries = Files.walk(dir)) {
            entries.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> { try { Files.deleteIfExists(p); } catch (java.io.IOException ignored) { } });
        } catch (Exception ignored) { }
    }

    public void testARunShownInThisWindowFlipsTheProjectsCardToTheInbox() throws Exception {
        showProjectsAndAwaitRow(panel, getProject());
        executionShown(ManagedSessionId.newId(), getProject());
        pump();
        assertFalse("the run's window shows the inbox", panel.browsingProjects());
    }

    public void testARunShownInAnotherWindowLeavesThisProjectsCardUp() throws Exception {
        otherRoot = Files.createTempDirectory("drydock-switch-other");
        Project other = ProjectManager.getInstance().createProject("switch-other", otherRoot.toString());
        assertNotNull("the second (headless) project opened", other);
        this.other = other;
        TaskTreePanel otherPanel = new TaskTreePanel(other);
        // The same headless-harness tree-UI rule as the first panel's setUp.
        otherPanel.tree().setUI(null);
        this.otherPanel = otherPanel;
        showProjectsAndAwaitRow(otherPanel, other);
        showProjectsAndAwaitRow(panel, getProject());

        executionShown(ManagedSessionId.newId(), other);
        pump();
        assertTrue("the window the run did not land in keeps its Projects card",
                panel.browsingProjects());
        assertFalse("the run's own window shows the inbox", otherPanel.browsingProjects());
    }

    /** Puts the panel on the Projects card and waits for its rows. */
    private void showProjectsAndAwaitRow(TaskTreePanel panel, Project window) {
        panel.showProjects(true);
        Predicate<Object> projectRow = o -> o instanceof TaskNode.ProjectRow row
                && row.project().id().equals(registered.id());
        await(() -> hasNode(panel.tree(), projectRow), "the Projects view's rows");
    }

    /** Publishes the registry's shown event the way a launch chain does, on the application bus. */
    private void executionShown(ManagedSessionId sessionId, Project window) {
        ApplicationManager.getApplication().getMessageBus().syncPublisher(AgentExecutionListener.TOPIC)
                .executionShown(sessionId, window);
    }

    private static boolean hasNode(JTree tree, Predicate<Object> match) {
        Object root = tree.getModel().getRoot();
        for (int i = 0; i < tree.getModel().getChildCount(root); i++) {
            Object node = tree.getModel().getChild(root, i);
            Object user = node instanceof javax.swing.tree.DefaultMutableTreeNode mutable
                    ? mutable.getUserObject() : node;
            if (match.test(user)) {
                return true;
            }
        }
        return false;
    }

    /** Spins (never sleeps) until the panel's own state satisfies the condition. */
    private void await(BooleanSupplier state, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TREE_SECONDS);
        while (!state.getAsBoolean()) {
            assertTrue(what + " did not arrive within " + TREE_SECONDS + " s", System.nanoTime() < deadline);
            pump();
        }
    }

    /** Drains the EDT queue a few rounds so queued rebuild passes and events land. */
    private static void pump() {
        for (int i = 0; i < 3; i++) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
            TimeoutUtil.sleep(20);
        }
    }
}
