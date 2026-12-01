package app.drydock.editorqa.transport;

import app.drydock.agent.api.AgentKind;
import app.drydock.agent.providers.pi.PiAgentProvider;
import app.drydock.agent.providers.pi.PiAgentProvider.HeadlessProcess;
import app.drydock.agent.providers.pi.internal.PiExecutableLocator;
import app.drydock.agent.providers.pi.internal.PiSessionStore;
import app.drydock.domain.ManagedSessionId;
import app.drydock.editorqa.EditorAskLane.EventKind;
import app.drydock.editorqa.EditorAskLane.WriteOutcome;
import app.drydock.editorqa.EditorAskLimits;
import app.drydock.editorqa.EditorAskLimits.RejectedInputException;
import app.drydock.editorqa.EditorAskPorts.LaunchOutcome;
import app.drydock.editorqa.EditorAskPorts.LaunchRequest;
import app.drydock.editorqa.EditorAskPorts.LaunchResult;
import app.drydock.editorqa.EditorAskPorts.Resumability;
import app.drydock.editorqa.EditorAskPrompt;
import app.drydock.lsp.LspServerProcess;
import app.drydock.state.json.JsonValue;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * The structured-transport ask path for Pi: one {@code pi --mode rpc} child
 * per Q&amp;A checkout row, a prompt per turn over JSONL, turn evidence taken
 * from the wire ({@code prompt} acceptance, {@code agent_settled}) instead
 * of scraped from a terminal. Only completed {@code text_end} blocks form
 * the durable answer; deltas are preview-only. The child is hosted by
 * {@link LspServerProcess} — the sanctioned long-lived-child shape (argument
 * list only, pipes, bounded shutdown); pi's own rpc-mode shutdown is stdin
 * EOF, which is exactly that host's graceful close.
 *
 * <p>Turn evidence mirrors {@code EditorAskLaunchPolicy}'s feed so the lane
 * cannot tell the transports apart: {@code SUBMITTED} on prompt acceptance
 * (the conversation id is proven by the same acceptance — no transcript
 * sniffing), {@code END}+{@code READY} on {@code agent_settled},
 * {@code ERROR} when the child dies mid-turn. Cursors are strictly
 * increasing per child, which spans the write turns of one execution and is
 * reset only when a fresh launch resets the lane's cursor with it.</p>
 *
 * <p>Extension UI: dialog methods are answered {@code cancelled: true} at
 * once — a read-only ask has nothing to approve, and an unanswered dialog
 * without a timeout would hang the turn. Fire-and-forget records are
 * ignored.</p>
 *
 * <p>Blocking methods ({@link #launch}, {@link #write}, {@link #stop}) run
 * off the EDT on the coordinator's executors. The settle path (commit, then
 * END/READY) runs on this transport's own single-thread executor so the
 * reader thread never blocks on a persistence write.</p>
 */
public final class PiRpcAskTransport implements AutoCloseable {

    private static final Logger LOG = System.getLogger(PiRpcAskTransport.class.getName());

    /** Read-only posture: the ask agent may read code but never write, edit
     * or run anything. A single builtin name is deliberate: an unknown name
     * in the allowlist disables everything silently, and "read" is the one
     * tool pi's own usage line names as always present.
     */
    static final List<String> TOOL_FLAGS = List.of("--tools", "read");

    /** The extension UI dialog methods: answered cancelled, never left blocking. */
    private static final List<String> DIALOG_METHODS = List.of("select", "confirm", "input", "editor");

    /**
     * The transport's credential generations live in a numeric space above
     * any MCP credential generation, so {@code Credentials.isCurrent} can
     * accept both paths' generations for the same row without ambiguity
     * (a row holds at most one live launch at a time, but its MCP credential
     * from an earlier session-pipeline launch stays registered).
     */
    private static final long GENERATION_BASE = 1_000_000_000L;

    /** Upper bound for {@code abort} to settle the run it interrupts. */
    private static final long ABORT_TIMEOUT_SECONDS = 15;

    /** What the transport reports outward; the platform adapts it to the service's event seams. */
    public interface Host {
        /** The launch's conversation id is proven: save it for the row. */
        void conversationProven(String root, String executionId, long generation, String conversationId);

        /** A lane event for the launch's current turn (SUBMITTED, END, READY, ERROR). */
        void event(String root, String executionId, long generation, EventKind kind, String marker, long cursor);

        /** A terminal turn failure with a user-facing, plugin-authored reason. */
        default void failure(String root, String executionId, long generation, String marker, long cursor,
                             String reason) {
            event(root, executionId, generation, EventKind.ERROR, marker, cursor);
        }

        /** A streamed answer fragment of the armed turn, for the inline preview. */
        void answerDelta(String root, String executionId, String marker, String delta);

        /**
         * The answer commit: the same seam the MCP answer tool drives.
         * {@code generation} is the transport generation the launch reported;
         * {@code rowId} names the catalog row.
         */
        boolean commit(String root, UUID rowId, long generation, String marker, String answer);

        /** The execution is over (child exit or stop); the coordinator ends the lane's execution. */
        void executionEnded(String root, String executionId, long generation);
    }

    /** One live child: identity, wire client and the armed turn's state. */
    private static final class Child {
        final UUID rowId;
        final String root;
        final String sessionId;
        final PiRpcClient client;
        final String executionId;
        final long generation;
        final long transportGeneration;
        final StringBuilder answer = new StringBuilder();
        String armedMarker;
        long cursor;
        int lastTextIndex = -1;
        boolean accepted;
        boolean settling;
        volatile boolean killed;

        Child(LaunchRequest request, String sessionId, PiRpcClient client, long transportGeneration) {
            this.rowId = request.row().value();
            this.root = request.root();
            this.executionId = request.executionId();
            this.generation = request.generation();
            this.sessionId = sessionId;
            this.client = client;
            this.transportGeneration = transportGeneration;
        }
    }

    private final Host host;
    private final Function<LaunchRequest, Path> executable;
    private final PiAgentProvider provider = new PiAgentProvider();
    private final Executor settleExecutor;
    private final ExecutorService ownedSettleExecutor;
    private final Duration responseTimeout;
    private final AtomicLong generations = new AtomicLong(GENERATION_BASE);
    private final Map<String, Child> byExecution = new ConcurrentHashMap<>();
    private final Map<UUID, Child> byRow = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public PiRpcAskTransport(Host host) {
        this(host, null, null);
    }

    PiRpcAskTransport(Host host, Function<LaunchRequest, Path> executable, Executor settleExecutor) {
        this(host, executable, settleExecutor, Duration.ofSeconds(PiRpcClient.RESPONSE_TIMEOUT_SECONDS));
    }

    /** Custom executable resolution, settle executor and response deadline (tests). */
    PiRpcAskTransport(Host host, Function<LaunchRequest, Path> executable, Executor settleExecutor,
                      Duration responseTimeout) {
        this.host = Objects.requireNonNull(host, "host");
        this.executable = executable;
        this.ownedSettleExecutor = settleExecutor != null ? null : Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "drydock-editor-ask-pi-rpc-settle");
            thread.setDaemon(true);
            return thread;
        });
        this.settleExecutor = settleExecutor != null ? settleExecutor : ownedSettleExecutor;
        this.responseTimeout = responseTimeout;
    }

    public LaunchResult launch(LaunchRequest r) {
        if (closed || r.harness() != AgentKind.PI) {
            return refused("the pi rpc transport is not available.");
        }
        String marker;
        try {
            marker = EditorAskPrompt.decode(r.prompt()).questionId();
        } catch (IllegalArgumentException e) {
            return refused("the editor question cannot be launched: " + e.getMessage());
        }
        Child child;
        try {
            child = spawn(r);
        } catch (RuntimeException | IOException e) {
            LOG.log(Level.WARNING, "pi rpc spawn failed", e);
            return refused("pi could not be started for the question: " + e.getMessage());
        }
        synchronized (child) {
            if (child.killed) {
                return failed("The pi RPC channel closed before accepting the question.");
            }
            arm(child, marker);
        }
        try {
            JsonValue response = prompt(child, marker, r.prompt(), true);
            if (started(response)) {
                return new LaunchResult(LaunchOutcome.STARTED, child.transportGeneration, null);
            }
            if (rejected(response)) {
                retire(child, null, false, false);
                return refused("pi did not start a run for the question.");
            }
            retire(child, null, true, true);
            return failed("Pi did not confirm that the question started.");
        } catch (Exception e) {
            retire(child, null, true, true);
            restoreInterrupt(e);
            return failed(e instanceof TimeoutException ? "Pi did not accept the question in time."
                    : "The pi RPC channel failed while accepting the question.");
        }
    }

    /** Whether {@code row} has a live child carrying this transport generation (answer-commit proof). */
    public boolean ownsGeneration(ManagedSessionId row, long generation) {
        Child child = byRow.get(row.value());
        return child != null && child.transportGeneration == generation && !child.killed;
    }

    /** The execution route remains owned until process shutdown has been confirmed. */
    public boolean owns(String executionId) {
        return byExecution.containsKey(executionId);
    }

    public WriteOutcome write(String executionId, long generation, String prompt) {
        Child child = byExecution.get(executionId);
        if (child == null || closed) {
            return WriteOutcome.REFUSED;
        }
        String marker;
        try {
            marker = EditorAskPrompt.decode(prompt).questionId();
        } catch (IllegalArgumentException e) {
            return WriteOutcome.REFUSED;
        }
        synchronized (child) {
            if (child.killed || child.generation != generation || child.armedMarker != null) {
                return WriteOutcome.REFUSED;
            }
            arm(child, marker);
        }
        try {
            JsonValue response = prompt(child, marker, prompt, false);
            if (started(response)) {
                return WriteOutcome.DELIVERED;
            }
            if (rejected(response)) {
                synchronized (child) {
                    if (!child.killed) {
                        disarm(child);
                    }
                }
                return WriteOutcome.REFUSED;
            }
        } catch (Exception e) {
            LOG.log(Level.WARNING, "pi rpc follow-up write failed", e);
            retire(child, null, true, true);
            restoreInterrupt(e);
            return WriteOutcome.FAILED;
        }
        // A queued or unrecognized response is not proof that nothing ran.
        retire(child, null, true, true);
        return WriteOutcome.FAILED;
    }

    private JsonValue prompt(Child child, String marker, String composed, boolean initial) throws Exception {
        var reply = child.client.command(JsonValue.JsonObject.empty()
                .put("type", new JsonValue.JsonString("prompt"))
                .put("message", new JsonValue.JsonString(EditorAskPrompt.toTextReply(composed))), response -> {
                    if (started(response) && submitted(child, marker) && initial) {
                        // Save the launch's conversation before settlement can release the next turn.
                        onSettleWorker(child, () -> {
                            if (!closed && !child.killed) {
                                try {
                                    host.conversationProven(child.root, child.executionId, child.generation,
                                            child.sessionId);
                                } catch (RuntimeException e) {
                                    LOG.log(Level.WARNING, "saving the pi rpc conversation failed", e);
                                }
                            }
                        });
                    }
                });
        try {
            return reply.get(responseTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            reply.cancel(false); // drop a late reply if this waiter timed out or was interrupted
        }
    }

    private static void arm(Child child, String marker) {
        child.armedMarker = marker;
    }

    private static void disarm(Child child) {
        child.armedMarker = null;
        child.answer.setLength(0);
        child.accepted = false;
        child.settling = false;
        child.lastTextIndex = -1;
    }

    /** Exact only when pi itself still has the session file; unknown is LOST. */
    public Resumability verifyConversation(String root, String conversationId) {
        try {
            return new PiSessionStore().existsForId(Path.of(root), conversationId)
                    ? Resumability.EXACT : Resumability.LOST;
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "verifying a pi rpc conversation failed", e);
            return Resumability.LOST;
        }
    }

    /** Ends this exact execution: abort an unsettled prompt, then close its child. */
    public void stop(String executionId) {
        Child child = byExecution.get(executionId);
        if (child != null) {
            retire(child, null, true, true);
        }
    }

    /** Kills every child; the service's shutdown owns the lane side. */
    @Override
    public void close() {
        List<Child> all;
        synchronized (byRow) {
            closed = true;
            all = List.copyOf(byRow.values());
        }
        try {
            all.forEach(child -> retire(child, null, false, false));
        } finally {
            if (ownedSettleExecutor != null) {
                ownedSettleExecutor.shutdown();
            }
        }
    }

    private static LaunchResult refused(String reason) {
        return new LaunchResult(LaunchOutcome.REFUSED, -1, reason);
    }

    private static LaunchResult failed(String reason) {
        return new LaunchResult(LaunchOutcome.FAILED, -1, reason);
    }

    private Child spawn(LaunchRequest r) throws IOException {
        Child existing = byRow.get(r.row().value());
        if (existing != null) {
            retire(existing, null, true, true);
        }
        Path override = executable == null ? null : executable.apply(r);
        PiAgentProvider pi = executable == null ? provider : new PiAgentProvider(new PiExecutableLocator(override));
        if (executable != null && override == null) {
            throw new IOException("the pi executable was not found.");
        }
        HeadlessProcess invocation = pi.headlessProcess()
                .orElseThrow(() -> new IOException("the pi executable was not found."));
        boolean resume = r.resumeConversationId().isPresent();
        String sessionId = r.resumeConversationId().orElseGet(() -> UUID.randomUUID().toString());
        List<String> command = new ArrayList<>(invocation.argv());
        command.addAll(List.of("--mode", "rpc", resume ? "--session" : "--session-id", sessionId));
        command.addAll(TOOL_FLAGS);
        r.model().filter(m -> !m.isBlank()).ifPresent(m -> command.addAll(List.of("--model", m)));
        Child child;
        synchronized (byRow) {
            if (closed || byRow.containsKey(r.row().value())) {
                throw new IOException("the previous pi RPC child has not stopped.");
            }
            LspServerProcess process = LspServerProcess.start(command, Path.of(r.root()),
                    invocation.environment(), invocation.unsetEnvironment());
            AtomicReference<Child> ref = new AtomicReference<>();
            PiRpcClient client = new PiRpcClient(process, record -> {
                Child bound = ref.get();
                if (bound != null) {
                    dispatch(bound, record);
                }
            });
            child = new Child(r, sessionId, client, generations.incrementAndGet());
            if (child.executionId != null) {
                byExecution.put(child.executionId, child);
            }
            byRow.put(child.rowId, child);
            ref.set(child);
        }
        child.client.terminalFuture().thenAccept(reason -> {
            if (!child.killed) {
                // A settlement already read from the wire gets to commit before exit cleanup.
                onSettleWorker(child, () -> retire(child, reason, false, true));
            }
        });
        return child;
    }

    // ---- reader-thread record dispatch ----

    private void dispatch(Child child, JsonValue record) {
        if (child.killed || !(record instanceof JsonValue.JsonObject object)) {
            return;
        }
        switch (string(object, "type")) {
            case "extension_ui_request" -> answerDialog(child, object);
            case "message_update" -> {
                if (object.get("assistantMessageEvent") instanceof JsonValue.JsonObject event) {
                    messageEvent(child, event);
                }
            }
            case "message_end" -> messageEnded(child);
            case "agent_settled" -> settled(child, bool(object, "aborted"));
            case null, default -> { }
        }
    }

    private boolean submitted(Child child, String marker) {
        synchronized (child) {
            if (child.killed || !marker.equals(child.armedMarker) || child.accepted) {
                return false;
            }
            child.accepted = true;
            host.event(child.root, child.executionId, child.generation, EventKind.SUBMITTED, marker, ++child.cursor);
            return true;
        }
    }

    private void answerDialog(Child child, JsonValue.JsonObject request) {
        String method = string(request, "method");
        if (method != null && DIALOG_METHODS.contains(method)) {
            JsonValue id = request.get("id");
            if (id == null) {
                LOG.log(Level.WARNING, "Pi RPC dialog request without an ID dropped");
                return;
            }
            child.client.send(JsonValue.JsonObject.empty()
                    .put("type", new JsonValue.JsonString("extension_ui_response"))
                    .put("id", id)
                    .put("cancelled", new JsonValue.JsonBoolean(true)));
        }
    }

    private void messageEvent(Child child, JsonValue.JsonObject event) {
        switch (string(event, "type")) {
            case "text_delta" -> {
                String delta = string(event, "delta");
                synchronized (child) {
                    if (streaming(child) && delta != null && !delta.isEmpty()) {
                        host.answerDelta(child.root, child.executionId, child.armedMarker, delta);
                    }
                }
            }
            case "text_end" -> appendBlock(child, event);
            case "message_end" -> messageEnded(child);
            case null, default -> { }
        }
    }

    private static boolean streaming(Child child) {
        return !child.killed && child.accepted && !child.settling && child.armedMarker != null;
    }

    private static void messageEnded(Child child) {
        synchronized (child) {
            // Indices are scoped to a message, not the turn. No preview text is promoted here.
            child.lastTextIndex = -1;
        }
    }

    private void appendBlock(Child child, JsonValue.JsonObject event) {
        String content = string(event, "content");
        if (content == null || content.isEmpty()) {
            return;
        }
        synchronized (child) {
            if (!streaming(child)) {
                return;
            }
            if (event.get("contentIndex") instanceof JsonValue.JsonNumber number) {
                int index = number.asInt();
                if (index <= child.lastTextIndex) {
                    return;
                }
                child.lastTextIndex = index;
            }
            int separator = child.answer.isEmpty() ? 0 : 2;
            if (content.length() <= EditorAskLimits.MAX_ANSWER_CHARS - child.answer.length() - separator) {
                if (separator != 0) {
                    child.answer.append("\n\n");
                }
                child.answer.append(content);
                return;
            }
        }
        retire(child, "The generated pi answer exceeded the size limit.", false, true);
    }

    /** Commit before END/READY, while retaining ownership until the settle task finishes. */
    private void settled(Child child, boolean aborted) {
        String marker;
        String answer;
        synchronized (child) {
            if (!streaming(child)) {
                return;
            }
            child.settling = true;
            marker = child.armedMarker;
            answer = child.answer.toString();
            child.answer.setLength(0);
        }
        onSettleWorker(child, () -> {
            if (closed || child.killed) {
                return;
            }
            String invalid = null;
            if (!aborted) {
                try {
                    host.commit(child.root, child.rowId, child.transportGeneration, marker,
                            EditorAskLimits.checkAnswer(answer));
                } catch (RejectedInputException e) {
                    invalid = answer.isBlank() ? "Pi returned no completed answer." : "Pi returned an invalid answer.";
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "committing a pi rpc answer failed", e);
                }
            }
            synchronized (child) {
                if (!child.killed) {
                    disarm(child);
                    if (invalid == null) {
                        host.event(child.root, child.executionId, child.generation, EventKind.END, marker, ++child.cursor);
                    } else {
                        host.failure(child.root, child.executionId, child.generation, marker, ++child.cursor, invalid);
                    }
                    host.event(child.root, child.executionId, child.generation, EventKind.READY, marker, ++child.cursor);
                }
            }
        });
    }

    private void onSettleWorker(Child child, Runnable work) {
        try {
            settleExecutor.execute(work);
        } catch (RejectedExecutionException e) {
            if (!closed) {
                retire(child, "The pi RPC turn could not be settled.", false, true);
            }
        }
    }

    /** Claim retirement once; never release the execution merely because the RPC channel died. */
    private void retire(Child child, String failure, boolean abort, boolean reportEnd) {
        boolean abortTurn;
        synchronized (child) {
            if (child.killed) {
                return;
            }
            child.killed = true;
            String marker = child.armedMarker;
            abortTurn = abort && marker != null && !child.settling;
            boolean accepted = child.accepted;
            disarm(child);
            if (failure != null && marker != null && accepted) {
                try {
                    host.failure(child.root, child.executionId, child.generation, marker, ++child.cursor, failure);
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "reporting a pi rpc turn failure failed", e);
                }
            }
        }
        try {
            if (abortTurn) {
                try {
                    child.client.command(JsonValue.JsonObject.empty().put("type", new JsonValue.JsonString("abort")))
                            .get(Math.min(TimeUnit.SECONDS.toMillis(ABORT_TIMEOUT_SECONDS), responseTimeout.toMillis()),
                                    TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    restoreInterrupt(e);
                    LOG.log(Level.WARNING, "pi rpc abort failed", e);
                }
            }
        } finally {
            try {
                child.client.close();
            } finally {
                Runnable ended = () -> {
                    byRow.remove(child.rowId, child);
                    if (child.executionId != null) {
                        byExecution.remove(child.executionId, child);
                        if (reportEnd && !closed) {
                            host.executionEnded(child.root, child.executionId, child.generation);
                        }
                    }
                };
                if (child.client.isProcessAlive()) {
                    child.client.exitFuture().thenRun(ended);
                } else {
                    ended.run();
                }
            }
        }
    }

    private static void restoreInterrupt(Exception e) {
        if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean started(JsonValue response) {
        return response instanceof JsonValue.JsonObject object && bool(object, "success")
                && "started".equals(disposition(object));
    }

    private static boolean rejected(JsonValue response) {
        return response instanceof JsonValue.JsonObject object
                && (object.get("success") instanceof JsonValue.JsonBoolean success && !success.value()
                    || bool(object, "success") && "handled".equals(disposition(object)));
    }

    private static String disposition(JsonValue.JsonObject response) {
        return response.get("data") instanceof JsonValue.JsonObject data ? string(data, "disposition") : null;
    }

    private static String string(JsonValue.JsonObject object, String key) {
        return object.get(key) instanceof JsonValue.JsonString s ? s.value() : null;
    }

    private static boolean bool(JsonValue.JsonObject object, String key) {
        return object.get(key) instanceof JsonValue.JsonBoolean b && b.value();
    }

}
