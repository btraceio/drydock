package app.drydock.mcp;

import app.drydock.domain.ManagedSessionId;
import app.drydock.mcp.IdeProjectOpenerDelegate.Outcome;
import app.drydock.mcp.McpSessionRegistry.Spawn;
import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonValue.JsonBoolean;
import app.drydock.state.json.JsonValue.JsonObject;
import app.drydock.state.json.JsonValue.JsonString;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdeProjectOpenerToolTest {

    private static final String TOOL = IdeProjectOpenerDelegate.TOOL_NAME;

    private McpSessionRegistry registry;
    private FakeMcpSessionContext context;
    private ManagedSessionId caller;
    private long generation;

    @BeforeEach
    void setUp() {
        registry = new McpSessionRegistry();
        context = new FakeMcpSessionContext();
        context.repositoryRoot = Optional.of(Path.of("/repos/drydock"));
        context.worktreePath = Optional.of(Path.of("/repos/drydock-wt"));
        caller = ManagedSessionId.newId();
        String token = registry.mint(caller, Spawn.FORBIDDEN);
        generation = registry.authenticate(token).orElseThrow().generation();
    }

    @Test
    void plainRouterDoesNotAdvertiseOrServeIdeOpenProject() {
        McpToolRouter plain = new McpToolRouter(context, registry, McpToolRouter.REVIEW_TOOLS_AND_RENAME);
        assertFalse(plain.serves(TOOL));
        assertFalse(names(plain.toolDescriptors()).contains(TOOL));
        assertThrows(McpToolException.class, () -> plain.call(caller, generation, TOOL, JsonObject.empty()));
    }

    @Test
    void wiredRouterListsAndDelegatesIdeOpenProject() throws Exception {
        AtomicReference<ManagedSessionId> seenCaller = new AtomicReference<>();
        McpToolRouter router = new McpToolRouter(context, registry, McpToolRouter.REVIEW_TOOLS_AND_RENAME);
        router.serveIdeProjectOpener(session -> {
            seenCaller.set(session);
            return new Outcome(true, false, "/repos/drydock-wt", "Opened worktree.");
        });

        assertTrue(router.serves(TOOL));
        assertEquals(1, names(router.toolDescriptors()).stream().filter(TOOL::equals).count());
        assertThrows(IllegalStateException.class, () -> router.serveIdeProjectOpener(
                session -> new Outcome(false, true, "/repos/drydock-wt", "dup")));

        JsonValue result = router.call(caller, generation, TOOL, JsonObject.empty());
        assertEquals(caller, seenCaller.get());
        JsonObject obj = (JsonObject) result;
        assertEquals(new JsonBoolean(true), obj.get("opened"));
        assertEquals(new JsonBoolean(false), obj.get("alreadyOpen"));
        assertEquals(new JsonString("/repos/drydock-wt"), obj.get("worktree"));
        assertEquals(new JsonString("Opened worktree."), obj.get("message"));
    }

    @Test
    void ideOpenProjectIsClassifiedAsInbound() {
        assertEquals(McpActivityLog.Direction.INBOUND, McpServer.directionOf(TOOL));
    }

    @Test
    void constructorRejectsIdeOpenProjectInStaticAllowlist() {
        assertThrows(IllegalArgumentException.class,
                () -> new McpToolRouter(context, registry, Set.of(TOOL)));
    }

    private static List<String> names(List<JsonValue> descriptors) {
        return descriptors.stream()
                .map(d -> ((JsonString) ((JsonObject) d).get("name")).value())
                .toList();
    }
}
