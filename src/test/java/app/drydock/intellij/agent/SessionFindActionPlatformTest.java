package app.drydock.intellij.agent;

import app.drydock.domain.ManagedSessionId;
import app.drydock.testing.FakeProgram;

import com.intellij.execution.ui.ConsoleViewContentType;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.impl.SimpleDataContext;
import com.intellij.openapi.components.ComponentManagerEx;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.impl.FileEditorManagerImpl;
import com.intellij.terminal.JBTerminalWidget;
import com.intellij.terminal.TerminalExecutionConsole;
import com.intellij.testFramework.HeavyPlatformTestCase;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.ServiceContainerUtil;
import com.intellij.testFramework.TestActionEvent;

import javax.swing.text.JTextComponent;

import java.awt.Component;
import java.awt.Container;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Find Text in Session against a real running session: the focused live
 * pane exposes its console's widget as the search target, the action opens
 * the terminal's built-in find bar over that console, and typing in it
 * produces match highlighting the terminal itself computed. A disabled
 * action explains itself when nothing is shown.
 */
public class SessionFindActionPlatformTest extends HeavyPlatformTestCase {

    private static final String ID = "Drydock.SessionHost.FindText";

    private final List<ManagedSessionId> started = new ArrayList<>();
    private AgentExecutionRegistry registry;
    private SessionHostController controller;
    private FileEditorManagerImpl files;
    private SessionHostFile hostFile;
    private ManagedSessionId session;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        registry = AgentExecutionRegistry.getInstance();
        controller = SessionHostController.getInstance(getProject());
        files = new FileEditorManagerImpl(getProject(), ((ComponentManagerEx) getProject()).getCoroutineScope());
        ServiceContainerUtil.replaceService(getProject(), FileEditorManager.class, files, getTestRootDisposable());
        hostFile = AgentConsoleFileSystem.getInstance().sessionHostFile();
        session = running();
        controller.show(session);
        mountLive();
        files.openFile(hostFile, true);
        waitFor(() -> controller.focusedPane().isPresent());
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            for (ManagedSessionId id : started) {
                registry.forget(id);
            }
        } finally {
            super.tearDown();
        }
    }

    private ManagedSessionId running() throws Exception {
        ManagedSessionId id = ManagedSessionId.newId();
        started.add(id);
        var future = registry.startArgv(id, Path.of(System.getProperty("java.io.tmpdir")),
                FakeProgram.command("sleep", "30"), getProject(), new AgentExecutionListener() { });
        waitFor(future::isDone);
        future.get(1, TimeUnit.SECONDS);
        return id;
    }

    /** Mounts the LIVE body by hand: the facts loader's own pass is asynchronous. */
    private void mountLive() {
        SessionPane pane = controller.paneFor(session);
        pane.show(new SessionPaneFacts(SessionPaneFacts.State.KNOWN, "", Optional.empty(), false,
                Optional.empty(), false, false), false);
        assertEquals(SessionPane.Body.LIVE, pane.shown());
    }

    private Optional<JBTerminalWidget> widget() {
        return registry.execution(session).flatMap(AgentExecution::console)
                .map(TerminalExecutionConsole::getTerminalWidget)
                .filter(java.util.Objects::nonNull);
    }

    private AnActionEvent event() {
        return TestActionEvent.createTestEvent(
                ActionManager.getInstance().getAction(ID), SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, getProject()).build());
    }

    public void testEnabledOverFocusedLiveConsole() {
        // The real facts loader's own (UNKNOWN in the test env) result can land
        // after setUp's mount and re-show the pane; pin the LIVE body again.
        mountLive();
        var event = event();
        var action = ActionManager.getInstance().getAction(ID);
        action.update(event);
        assertTrue(event.getPresentation().isEnabled());
    }

    public void testDisabledWithoutAShownSession() throws Exception {
        controller.focusDeparted();
        waitFor(() -> controller.focusedPane().isEmpty());
        var event = event();
        var action = ActionManager.getInstance().getAction(ID);
        action.update(event);
        assertFalse(event.getPresentation().isEnabled());
    }

    public void testFindBarOpensAndSearchesTheConsoleOutput() throws Exception {
        // Pin the LIVE body again (see testEnabledOverFocusedLiveConsole): the
        // action resolves its target through the focused pane's searchTarget.
        mountLive();
        TerminalExecutionConsole console = registry.execution(session)
                .flatMap(AgentExecution::console).orElseThrow();
        console.print("FindMeMarker\n", ConsoleViewContentType.NORMAL_OUTPUT);
        console.flushImmediately();
        JBTerminalWidget target = widget().orElseThrow();
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertEquals("no search field before Find Text in Session", 0,
                findTextFields(console.getComponent()).size());

        // Drive the registered action, exactly as the toolbar button does:
        // target resolution through SessionHostController.focusedPane() and
        // SessionPane.searchTarget(), then the widget's own Find action.
        assertSame("the focused pane's search target is this console's widget", target,
                controller.focusedPane().flatMap(SessionPane::searchTarget).orElseThrow());
        var action = ActionManager.getInstance().getAction(ID);
        assertTrue("registered as Find Text in Session", action instanceof SessionFindAction);
        var event = event();
        action.update(event);
        assertTrue("enabled over the focused live console", event.getPresentation().isEnabled());
        action.actionPerformed(event);

        waitFor(() -> !findTextFields(console.getComponent()).isEmpty());
        List<JTextComponent> fields = findTextFields(console.getComponent());
        assertFalse("the find bar mounted a search field", fields.isEmpty());
        assertNull("no matches before anything is typed", target.getTerminalPanel().getFindResult());

        JTextComponent field = findTextFields(console.getComponent()).get(0);
        field.setText("FindMeMarker");

        waitFor(() -> target.getTerminalPanel().getFindResult() != null
                && !target.getTerminalPanel().getFindResult().getItems().isEmpty());
    }

    /** Every editable text component under {@code root}: before Find Text in Session runs there are none. */
    private static List<JTextComponent> findTextFields(Component root) {
        List<JTextComponent> found = new ArrayList<>();
        collect(root, found);
        return found;
    }

    private static void collect(Component component, List<JTextComponent> found) {
        if (component instanceof JTextComponent text) {
            found.add(text);
            return;
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                collect(child, found);
            }
        }
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            assertTrue("condition not met within 10 s", System.currentTimeMillis() <= deadline);
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
            Thread.sleep(20);
        }
    }
}
