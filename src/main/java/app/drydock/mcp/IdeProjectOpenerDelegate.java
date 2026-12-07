package app.drydock.mcp;

import app.drydock.domain.ManagedSessionId;
import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonValue.JsonBoolean;
import app.drydock.state.json.JsonValue.JsonObject;
import app.drydock.state.json.JsonValue.JsonString;

import java.util.Objects;

/**
 * The optional local {@code ide_open_project} seam of {@link McpToolRouter},
 * following the {@link EditorAskAnswerDelegate} pattern: a router without one
 * neither lists nor serves the tool.
 *
 * <p>The target worktree is always derived from the authenticated {@code caller}
 * session, never from model-supplied arguments.</p>
 */
public interface IdeProjectOpenerDelegate {

    /** The one tool name this seam adds to a router. */
    String TOOL_NAME = "ide_open_project";

    /** The result of opening (or confirming open) the caller's worktree in IntelliJ. */
    record Outcome(boolean opened, boolean alreadyOpen, String worktree, String message) {
        public Outcome {
            Objects.requireNonNull(worktree, "worktree");
            Objects.requireNonNull(message, "message");
        }
    }

    /**
     * Ensures the caller session's local worktree is open as a project in the
     * running IntelliJ so the IDE's MCP server ({@code ide_*}) can serve it.
     * Idempotent: an already-open project returns {@code alreadyOpen = true}
     * and refreshes any on-demand idle TTL.
     */
    Outcome openForSession(ManagedSessionId caller) throws McpToolException;

    /** The tool descriptor served while a delegate is present. */
    static JsonValue descriptor() {
        return TaskToolCodec.descriptor(TOOL_NAME,
                "Opens this session's worktree as an ephemeral IntelliJ project so the jetbrains "
                        + "MCP tools (ide_*) can serve it, restoring focus to the previous window. "
                        + "Call this if an ide_* tool reports that the worktree is not open as a "
                        + "project. The project closes automatically when the session finishes or "
                        + "goes idle.",
                JsonObject.empty());
    }

    /** Delegates once and encodes the outcome as JSON. */
    static JsonValue invoke(IdeProjectOpenerDelegate delegate, ManagedSessionId caller) throws McpToolException {
        Outcome outcome = delegate.openForSession(caller);
        return JsonObject.empty()
                .put("opened", new JsonBoolean(outcome.opened()))
                .put("alreadyOpen", new JsonBoolean(outcome.alreadyOpen()))
                .put("worktree", new JsonString(outcome.worktree()))
                .put("message", new JsonString(outcome.message()));
    }
}
