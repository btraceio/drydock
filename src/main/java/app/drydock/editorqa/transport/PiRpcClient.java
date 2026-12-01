package app.drydock.editorqa.transport;

import app.drydock.lsp.LspServerProcess;
import app.drydock.state.json.JsonParser;
import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonWriter;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Pi's LF-delimited JSONL channel. Validated command replies go only to
 * their own command; session records go to the listener. Both callbacks
 * run on the reader thread in wire order, before the command waiter wakes.
 */
public final class PiRpcClient implements AutoCloseable {

    private static final Logger LOG = System.getLogger(PiRpcClient.class.getName());
    static final long RESPONSE_TIMEOUT_SECONDS = 30;
    // Session events can carry message/tool metadata in addition to the (much smaller) saved answer.
    static final int MAX_RECORD_BYTES = 1024 * 1024;

    public interface Listener {
        void onRecord(JsonValue record);
    }

    public static final class ClosedException extends IllegalStateException {
        ClosedException(String message) {
            super(message);
        }
    }

    private record Pending(String command, Consumer<JsonValue> onResponse, CompletableFuture<JsonValue> result) {
    }

    private final LspServerProcess child;
    private final Listener listener;
    private final OutputStream stdin;
    private final Map<Long, Pending> pending = new HashMap<>(); // also guards closed and nextId
    private final CompletableFuture<String> terminal = new CompletableFuture<>();
    private long nextId;
    private volatile boolean closed;

    public PiRpcClient(LspServerProcess child, Listener listener) {
        this.child = child;
        this.listener = listener;
        this.stdin = child.stdin();
        Thread.ofVirtual().name("pi-rpc-reader").start(this::readLoop);
        // Let the reader drain records already written before exit. The fallback also
        // covers inherited pipe handles that keep stdout open after the child is gone.
        child.exitFuture().thenRunAsync(() -> terminate("The pi RPC child exited."),
                CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS));
    }

    public CompletableFuture<JsonValue> command(JsonValue.JsonObject command) {
        return command(command, ignored -> { });
    }

    /** A correlated reply is delivered to onResponse before the next session record. */
    public CompletableFuture<JsonValue> command(JsonValue.JsonObject command, Consumer<JsonValue> onResponse) {
        long id;
        Pending request = new Pending(string(command, "type"), onResponse, new CompletableFuture<>());
        synchronized (pending) {
            if (closed) {
                return CompletableFuture.failedFuture(new ClosedException("The pi RPC child is closed."));
            }
            id = ++nextId;
            pending.put(id, request);
        }
        request.result().orTimeout(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete((r, e) -> {
            synchronized (pending) {
                pending.remove(id, request);
            }
        });
        try {
            write(command.put("id", JsonValue.JsonNumber.of(id)));
        } catch (IOException e) {
            request.result().completeExceptionally(new ClosedException("Writing to the pi RPC child failed."));
        }
        return request.result();
    }

    private void readLoop() {
        String reason = "The pi RPC output stream closed.";
        try (var reader = new BufferedInputStream(child.stdout())) {
            byte[] line = new byte[MAX_RECORD_BYTES];
            int size = 0;
            int b;
            while (!closed && (b = reader.read()) != -1) {
                if (b == '\n') {
                    readRecord(line, size);
                    size = 0;
                } else if (size == line.length) {
                    reason = "A pi RPC output record exceeded the size limit.";
                    LOG.log(Level.WARNING, reason);
                    break;
                } else {
                    line[size++] = (byte) b;
                }
            }
        } catch (IOException e) {
            LOG.log(Level.DEBUG, "pi RPC stdout read ended", e);
        } finally {
            terminate(reason);
        }
    }

    private void readRecord(byte[] line, int size) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line, 0, size)).toString();
            if (text.isBlank()) {
                return;
            }
            JsonValue record = JsonParser.parseStrict(text, 64);
            if (record instanceof JsonValue.JsonObject object && "response".equals(string(object, "type"))) {
                correlate(object);
            } else {
                listener.onRecord(record);
            }
        } catch (CharacterCodingException | RuntimeException e) {
            // Parser failures can contain the record, including generated text. Never log it.
            LOG.log(Level.WARNING, "Invalid pi RPC record dropped or listener failed");
        }
    }

    private void correlate(JsonValue.JsonObject response) {
        if (!(response.get("id") instanceof JsonValue.JsonNumber number)) {
            LOG.log(Level.WARNING, "pi RPC response without a numeric ID dropped");
            return;
        }
        long id = number.asLong(); // rejects fractional and out-of-range IDs inside the record boundary
        String command = string(response, "command");
        Pending request;
        synchronized (pending) {
            request = pending.get(id);
            if (command == null || request == null || !command.equals(request.command())
                    || request.result().isDone() || closed) {
                LOG.log(Level.WARNING, "Unmatched pi RPC response dropped");
                return;
            }
            pending.remove(id);
        }
        try {
            request.onResponse().accept(response);
            request.result().complete(response);
        } catch (RuntimeException e) {
            request.result().completeExceptionally(e);
            LOG.log(Level.WARNING, "pi RPC command callback failed", e);
        }
    }

    private static String string(JsonValue.JsonObject object, String key) {
        return object.get(key) instanceof JsonValue.JsonString s ? s.value() : null;
    }

    private void terminate(String reason) {
        List<Pending> unanswered;
        synchronized (pending) {
            if (closed) {
                return;
            }
            closed = true;
            unanswered = List.copyOf(pending.values());
            pending.clear();
        }
        unanswered.forEach(request -> request.result().completeExceptionally(new ClosedException(reason)));
        terminal.complete(reason);
    }

    /** Sends an uncorrelated, one-way extension UI reply. */
    public void send(JsonValue.JsonObject record) {
        try {
            if (!closed) {
                write(record);
            }
        } catch (IOException e) {
            terminate("Writing to the pi RPC child failed.");
        }
    }

    private void write(JsonValue.JsonObject record) throws IOException {
        byte[] line = (JsonWriter.writeCompact(record) + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (stdin) {
            stdin.write(line);
            stdin.flush();
        }
    }

    /** Completes once on loss of the channel, even if the process is still alive. */
    public CompletableFuture<String> terminalFuture() {
        return terminal;
    }

    public boolean isProcessAlive() {
        return child.isAlive();
    }

    /** Independent proof of process shutdown, used before releasing the lane. */
    public CompletableFuture<Integer> exitFuture() {
        return child.exitFuture();
    }

    @Override
    public void close() {
        terminate("The pi RPC channel was closed.");
        child.close();
    }
}
