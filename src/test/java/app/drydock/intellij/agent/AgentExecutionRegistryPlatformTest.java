package app.drydock.intellij.agent;

import app.drydock.domain.ManagedSessionId;
import app.drydock.testing.FakeProgram;
import app.drydock.testing.Hosts;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.util.Disposer;
import com.intellij.terminal.TerminalExecutionConsole;
import com.intellij.testFramework.LeakHunter;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.util.messages.MessageBusConnection;
import com.jediterm.terminal.model.TerminalLine;
import com.jediterm.terminal.model.TerminalTextBuffer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The registry that owns agent processes, in a booted IDE with a real PTY
 * child: one process per session, shown in at most one place, kept alive
 * when nothing shows it, and every end reported exactly once to whoever
 * started it.
 *
 * <p>One project only — {@code BasePlatformTestCase} has one — so a move is
 * {@code moveTo} this same project: the registry builds a new console exactly
 * as it does for another window. The real two-window move is a live check.</p>
 */
public class AgentExecutionRegistryPlatformTest extends BasePlatformTestCase {

    /**
     * Under Windows' ConPTY a console child that has not enabled VT input
     * reads cooked input, so the bracketed-paste markers never reach this
     * Java fake as bytes. A real agent TUI enables VT input; whether it then
     * sees the paste is unverified on Windows, and this fake cannot show it.
     */
    @Override
    protected boolean shouldRunTest() {
        return super.shouldRunTest()
                && !(Hosts.windows() && "testAPromptReachesARunningAgentAsOneSubmittedBracketedPaste".equals(getName()));
    }

    /** Prints a replay-sized numbered payload, then idles: a stand-in agent. */
    private static final List<String> STREAMING = FakeProgram.steps("lines=3000", "sleep=30");

    /** What the starting window's session service would be told. */
    private record Ended(ManagedSessionId id, boolean stopRequested, Integer exitCode) {
    }

    private final List<Ended> ended = new CopyOnWriteArrayList<>();
    /** Whether the registry still knew the session when its owner heard of the end. */
    private final List<Boolean> knownWhenEnded = new CopyOnWriteArrayList<>();
    private final AgentExecutionListener owner = new AgentExecutionListener() {
        @Override
        public void executionTerminated(ManagedSessionId sessionId, boolean stopRequested, Integer exitCode) {
            knownWhenEnded.add(registry.execution(sessionId).isPresent());
            ended.add(new Ended(sessionId, stopRequested, exitCode));
        }
    };

    private AgentExecutionRegistry registry;
    private ManagedSessionId id;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        registry = AgentExecutionRegistry.getInstance();
        id = ManagedSessionId.newId();
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            registry.forget(id);
            waitFor(() -> registry.execution(id).isEmpty());
        } finally {
            super.tearDown();
        }
    }

    private AgentExecution start(List<String> argv) throws Exception {
        Path cwd = Path.of(System.getProperty("java.io.tmpdir"));
        var started = registry.startArgv(id, cwd, argv, getProject(), owner);
        waitFor(started::isDone);
        return started.get(1, TimeUnit.SECONDS);
    }

    /** Polls, pumping the EDT (the test runs on it), for up to ten seconds. */
    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail("condition not met within 10 s");
            }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
            Thread.sleep(20);
        }
    }

    private static String text(TerminalExecutionConsole console) {
        return console.getTerminalWidget().getTerminalTextBuffer().getScreenLines()
                + console.getTerminalWidget().getTerminalTextBuffer().getHistoryLinesStorage().toString();
    }

    public void testAStartedAgentIsShownInItsHostAndRunsOnce() throws Exception {
        start(STREAMING);

        assertEquals(getProject(), registry.host(id).orElseThrow());
        assertTrue(registry.isRunning(id));
        assertEquals(List.of(id), registry.runningShownIn(getProject()));
        var second = registry.startArgv(id, Path.of("/tmp"), STREAMING, getProject(), owner);
        waitFor(second::isDone);
        try {
            second.get();
            fail("a second start of a running session must fail");
        } catch (ExecutionException e) {
            assertInstanceOf(e.getCause(), IllegalStateException.class);
        }
    }

    public void testShowingAgainMidStreamKeepsTheProcessAndSwapsTheConsole() throws Exception {
        AgentExecution execution = start(STREAMING);
        long pid = execution.handler().getProcess().pid();
        TerminalExecutionConsole before = execution.console().orElseThrow();
        Thread.sleep(300);

        assertSame(execution, registry.show(id, getProject()).orElseThrow());
        assertSame(before, execution.console().orElseThrow());
        registry.moveTo(id, getProject());

        TerminalExecutionConsole after = execution.console().orElseThrow();
        assertNotSame(before, after);
        assertTrue(Disposer.isDisposed(before));
        assertEquals(pid, execution.handler().getProcess().pid());
        assertTrue(registry.isRunning(id));
    }

    public void testAConsoleMovedAwayFromIsNotKeptByTheProcess() throws Exception {
        AgentExecution execution = start(STREAMING);
        TerminalExecutionConsole before = execution.console().orElseThrow();

        registry.moveTo(id, getProject());

        // The process lives on; a console it no longer feeds must not live
        // on with it, holding its screen buffer, for every move.
        LeakHunter.checkLeak(execution.handler(), TerminalExecutionConsole.class, console -> console == before);
    }

    public void testAReleasedAgentKeepsRunningAndIsNotShown() throws Exception {
        start(STREAMING);
        Thread.sleep(300);

        registry.release(id);

        assertTrue(registry.host(id).isEmpty());
        assertTrue(registry.isRunning(id));
        assertTrue(registry.shownIn(getProject()).isEmpty());
        AgentExecution shown = registry.show(id, getProject()).orElseThrow();
        waitFor(() -> text(shown.console().orElseThrow()).contains("LINE 003000"));
    }

    public void testStoppingANotShownAgentStillReportsTheStop() throws Exception {
        start(STREAMING);
        registry.release(id);

        registry.stop(id);

        waitFor(() -> !ended.isEmpty());
        Thread.sleep(200);
        assertEquals(1, ended.size());
        assertTrue(ended.get(0).stopRequested());
    }

    /**
     * The requested-client-end marks (review R1): an explicit Stop is
     * identified before its kill — pending verdict first, the kill's verdict
     * once it returned — and a close that overwrites the mark keeps its own
     * origin, so the Stop's late verdict cannot relabel a close. Each end
     * mark is scoped: ended by its own origin, cleared outright for a new
     * launch.
     */
    public void testRequestedClientEndMarksCarryOriginAndVerdict() {
        AgentExecutionRegistry.RemoteClientEnds ends = registry.remoteClientEnds();

        ends.beginExplicitStop(id);
        AgentExecutionRegistry.RemoteClientEnds.RequestedEnd pending = ends.requestedEnd(id).orElseThrow();
        assertEquals(AgentExecutionRegistry.RemoteClientEnds.Origin.EXPLICIT_STOP, pending.origin());
        assertTrue("the kill has not concluded yet", pending.killConfirmed().isEmpty());

        ends.stopVerdict(id, true);
        AgentExecutionRegistry.RemoteClientEnds.RequestedEnd verdict = ends.requestedEnd(id).orElseThrow();
        assertEquals(Optional.of(true), verdict.killConfirmed());

        ends.beginClose(id);   // a window close racing the Stop keeps its own origin
        ends.stopVerdict(id, true);
        assertEquals(AgentExecutionRegistry.RemoteClientEnds.Origin.CLOSE, ends.requestedEnd(id).orElseThrow().origin());

        ends.endExplicitStop(id);
        assertTrue("ending the explicit stop leaves the close mark", ends.requestedEnd(id).isPresent());
        ends.endClose(id);
        assertTrue(ends.requestedEnd(id).isEmpty());

        ends.beginClose(id);
        assertTrue(ends.hasLiveExecution(id) == registry.isRunning(id));
        ends.clear(id);
        assertTrue(ends.requestedEnd(id).isEmpty());
    }

    /** The end's delivery consumes its requested-end mark, so it can never steer a later end. */
    public void testARequestedClientEndMarkIsConsumedByTheEndDelivery() throws Exception {
        start(FakeProgram.command("sleep", "30"));

        registry.remoteClientEnds().beginClose(id);
        assertTrue(registry.remoteClientEnds().requestedEnd(id).isPresent());

        registry.stop(id);

        waitFor(() -> !ended.isEmpty() && registry.remoteClientEnds().requestedEnd(id).isEmpty());
        assertTrue("the delivered end consumed its mark",
                registry.remoteClientEnds().requestedEnd(id).isEmpty());
    }

    public void testReplacementStopKillsTheAgentChildBeforeTheWrapperReportsDone() throws Exception {
        Path pidFile = Files.createTempFile("drydock-agent-child", ".pid");
        long childPid = -1;
        try {
            start(FakeProgram.steps("child-pid=" + pidFile));
            waitFor(() -> {
                try {
                    return Files.size(pidFile) > 0;
                } catch (java.io.IOException e) {
                    return false;
                }
            });
            childPid = Long.parseLong(Files.readString(pidFile));

            registry.stopProcessTree(id);

            long capturedChildPid = childPid;
            waitFor(() -> !registry.isRunning(id)
                    && ProcessHandle.of(capturedChildPid).map(handle -> !handle.isAlive()).orElse(true));
        } finally {
            if (childPid > 0) {
                ProcessHandle.of(childPid).ifPresent(ProcessHandle::destroyForcibly);
            }
            Files.deleteIfExists(pidFile);
        }
    }

    public void testShowingAFinishedAgentAttachesNoInput() throws Exception {
        AgentExecution execution = start(FakeProgram.steps("print=done"));
        waitFor(() -> !registry.isRunning(id));

        registry.moveTo(id, getProject());

        // Its transcript is still there to read, dimmed by the tab.
        assertFalse(registry.isRunning(id));
        TerminalExecutionConsole console = execution.console().orElseThrow();
        waitFor(() -> text(console).contains("done"));
    }

    public void testAColourAnAgentSetsSurvivesAChunkBoundary() throws Exception {
        // Two separate writes: red is switched on in the first, the text it
        // colours arrives in the second. The console must not reset or
        // recolour output between chunks.
        AgentExecution execution = start(FakeProgram.steps(
                "print=ab\\e[31mc", "sleep=0.5", "print=de\\e[0m\\n", "sleep=30"));
        TerminalExecutionConsole console = execution.console().orElseThrow();
        waitFor(() -> text(console).contains("abcde"));

        TerminalLine line = lineContaining(console, "abcde");
        int at = line.getText().indexOf("abcde");
        assertEquals(line.getStyleAt(at + 2).getForeground(), line.getStyleAt(at + 3).getForeground());
        assertFalse(line.getStyleAt(at).getForeground() != null
                && line.getStyleAt(at).getForeground().equals(line.getStyleAt(at + 2).getForeground()));
    }

    public void testBareCarriageReturnRemainsATerminalCursorControl() throws Exception {
        AgentExecution execution = start(FakeProgram.steps("print=ABCDE\\rZ", "sleep=30"));
        TerminalExecutionConsole console = execution.console().orElseThrow();

        waitFor(() -> text(console).contains("ZBCDE"));
        assertFalse(text(console), text(console).contains("ABCDE\nZ"));
    }

    private static TerminalLine lineContaining(TerminalExecutionConsole console, String text) {
        TerminalTextBuffer buffer = console.getTerminalWidget().getTerminalTextBuffer();
        for (int row = 0; row < buffer.getHeight(); row++) {
            TerminalLine line = buffer.getLine(row);
            if (line.getText().contains(text)) {
                return line;
            }
        }
        throw new AssertionError("no line contains " + text);
    }

    public void testAnAgentThatEndedWhileNotShownCannotBeShown() throws Exception {
        // Long enough to end only after the release below, even on a loaded
        // runner: an agent that ends while shown is kept for its transcript.
        start(FakeProgram.command("sleep", "1"));
        registry.release(id);
        waitFor(() -> !ended.isEmpty());

        // Settled before the owner was told, not some time after: a show
        // acting on the report must find nothing rather than race the end.
        assertEquals(List.of(false), knownWhenEnded);
        assertTrue(registry.show(id, getProject()).isEmpty());
        assertTrue(registry.execution(id).isEmpty());
    }

    public void testForgettingANotShownAgentLeavesNothing() throws Exception {
        start(STREAMING);
        registry.release(id);

        registry.forget(id);

        waitFor(() -> registry.execution(id).isEmpty());
        waitFor(() -> !ended.isEmpty());
    }

    public void testForgettingFromABackgroundThreadClearsTheViewOnTheEdt() throws Exception {
        AgentExecution execution = start(STREAMING);
        TerminalExecutionConsole console = execution.console().orElseThrow();

        // Done runs this from the session service's executor.
        Thread forgetter = new Thread(() -> registry.forget(id));
        forgetter.start();
        forgetter.join();

        // The console and host are EDT state: untouched until the EDT gets to it.
        assertSame(console, execution.console().orElse(null));
        waitFor(() -> execution.console().isEmpty() && execution.host().isEmpty());
        assertTrue(Disposer.isDisposed(console));
    }

    public void testANaturalExitIsReportedOnceAsNotRequested() throws Exception {
        start(FakeProgram.steps("exit=3"));

        waitFor(() -> !ended.isEmpty());
        Thread.sleep(200);
        assertEquals(List.of(new Ended(id, false, 3)), ended);
    }

    /**
     * Echoes each input line as {@code GOT[line]} until EOF, then idles. The
     * bracketed-paste markers are removed first, so the echo is the prompt.
     */
    private static final List<String> READS_A_LINE = FakeProgram.steps("echo-lines", "sleep=30");

    public void testAPromptReachesARunningAgentAsOneSubmittedBracketedPaste() throws Exception {
        AgentExecution execution = start(FakeProgram.steps("paste-check=hello review", "sleep=30"));

        assertEquals(PromptOutcome.DELIVERED, registry.submitPrompt(id, "hello review"));

        TerminalExecutionConsole console = execution.console().orElseThrow();
        waitFor(() -> text(console).contains("PASTED[ok]") || text(console).contains("RAW[other]"));
        assertTrue(text(console).contains("PASTED[ok]"));
    }

    public void testAPromptWithAnEscapeIsRefusedAndNothingIsWritten() throws Exception {
        AgentExecution execution = start(READS_A_LINE);

        assertEquals(PromptOutcome.REFUSED, registry.submitPrompt(id, "a\u001b[201~b"));
        assertEquals(PromptOutcome.DELIVERED, registry.submitPrompt(id, "after"));

        TerminalExecutionConsole console = execution.console().orElseThrow();
        waitFor(() -> text(console).contains("GOT[after]"));
        assertFalse(text(console).contains("GOT[ab]"));
    }

    public void testFramedWrapsThePromptInABracketedPasteAndSubmitsIt() {
        assertEquals("\u001b[200~hi\u001b[201~\r",
                new String(AgentExecutionRegistry.framed("hi"), StandardCharsets.UTF_8));
    }

    public void testAPromptToASessionWithNoAgentIsRefused() {
        assertEquals(PromptOutcome.REFUSED, registry.submitPrompt(ManagedSessionId.newId(), "hello"));
    }

    public void testAMultiLinePromptIsRefusedAndNothingIsWritten() throws Exception {
        AgentExecution execution = start(READS_A_LINE);

        assertEquals(PromptOutcome.REFUSED, registry.submitPrompt(id, "a\nb"));
        assertEquals(PromptOutcome.REFUSED, registry.submitPrompt(id, "a\rb"));
        assertEquals(PromptOutcome.DELIVERED, registry.submitPrompt(id, "after"));

        TerminalExecutionConsole console = execution.console().orElseThrow();
        waitFor(() -> text(console).contains("GOT[after]"));
        // "GOT[a" would also match "GOT[after]"; a leaked half-line would echo as "GOT[a]" or "GOT[b]".
        assertFalse(text(console).contains("GOT[a]"));
        assertFalse(text(console).contains("GOT[b]"));
    }

    public void testWritePromptDeliversWhileTheProcessIsStillRunning() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] line = "hi\r".getBytes(StandardCharsets.UTF_8);

        assertEquals(PromptOutcome.DELIVERED,
                AgentExecutionRegistry.writePrompt(id, out, line, () -> true));
        assertEquals("hi\r", out.toString(StandardCharsets.UTF_8));
    }

    public void testWritePromptFailsWhenTheProcessEndedAfterTheWrite() {
        assertEquals(PromptOutcome.FAILED, AgentExecutionRegistry.writePrompt(
                id, new ByteArrayOutputStream(), new byte[] {'x'}, () -> false));
    }

    public void testWritePromptFailsWhenTheWriteThrows() {
        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("broken pipe");
            }
        };

        assertEquals(PromptOutcome.FAILED,
                AgentExecutionRegistry.writePrompt(id, broken, new byte[] {'x'}, () -> true));
    }

    public void testTheWindowServiceAnswersOnlyForWhatItShows() throws Exception {
        start(STREAMING);
        AgentExecutionService window = AgentExecutionService.getInstance(getProject());
        assertTrue(window.isRunning(id));

        registry.release(id);

        assertFalse(window.isRunning(id));
        assertTrue(registry.isRunning(id));
    }

    /** A real application-bus listener, so the events counted are the ones a subscriber really receives. */
    public void testMarkStartingPublishesOnlyOnChangeAndReflectsTheSet() {
        List<Boolean> events = new CopyOnWriteArrayList<>();
        MessageBusConnection connection = ApplicationManager.getApplication().getMessageBus().connect();
        try {
            connection.subscribe(AgentExecutionListener.TOPIC, new AgentExecutionListener() {
                @Override
                public void executionStarting(ManagedSessionId sessionId, boolean starting) {
                    if (id.equals(sessionId)) {
                        events.add(starting);
                    }
                }
            });

            assertFalse(registry.isStarting(id));
            registry.markStarting(id, true);
            assertTrue(registry.isStarting(id));
            assertEquals(Set.of(id), registry.starting());
            registry.markStarting(id, true);
            assertTrue(registry.isStarting(id));
            registry.markStarting(id, false);

            // true, true, false → exactly the two changes, never one per call.
            assertEquals(List.of(true, false), events);
            assertFalse(registry.isStarting(id));
            assertTrue(registry.starting().isEmpty());
        } finally {
            connection.disconnect();
        }
        ManagedSessionId other = ManagedSessionId.newId();
        assertFalse(registry.isStarting(other));
        assertTrue(registry.starting().isEmpty());
    }

    /** The O(1) membership the per-update callers use, following {@code markMoving}. */
    public void testIsMovingFollowsMarkMoving() {
        assertFalse(registry.isMoving(id));
        registry.markMoving(id, true);
        assertTrue(registry.isMoving(id));
        registry.markMoving(id, false);
        assertFalse(registry.isMoving(id));
    }
}
