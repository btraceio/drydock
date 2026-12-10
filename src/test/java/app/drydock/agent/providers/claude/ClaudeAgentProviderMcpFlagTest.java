package app.drydock.agent.providers.claude;

import app.drydock.agent.api.AgentContext;
import app.drydock.agent.api.CreateContext;
import app.drydock.agent.api.McpAccess;
import app.drydock.agent.api.RemoteLaunchSupport;
import app.drydock.agent.api.RemotePersistence;
import app.drydock.agent.api.ResumeContext;
import app.drydock.agent.api.StdioMcpServer;
import app.drydock.agent.providers.claude.internal.ClaudeExecutableLocator;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.SshRemote;
import app.drydock.state.json.JsonParser;
import app.drydock.state.json.JsonValue;
import app.drydock.testing.Hosts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code --mcp-config} half of {@link ClaudeAgentProvider}'s command
 * construction: the flag that makes a launched {@code claude} able to call
 * back into this app (see {@code app.drydock.mcp.McpServer}).
 *
 * <p>Driven through the real {@code buildCreateCommand}/{@code
 * buildResumeCommand} against a hand-written stub {@code claude} shell script
 * (plan section 22.1/22.2: real subprocesses, no mocks), because whether the
 * flag is emitted depends on what the installed binary's {@code --help}
 * advertises -- a provider-internal detail deliberately not exposed on the
 * SPI.</p>
 */
class ClaudeAgentProviderMcpFlagTest {

    private static final Optional<McpAccess> NO_MCP = Optional.empty();
    private static final Optional<McpAccess> SOME_MCP = Optional.of(new McpAccess(
            "http://127.0.0.1:51234/mcp", "tok-abc", Optional.of(Path.of("/base/mcp/abc.json"))));

    /**
     * A stub whose {@code --help} advertises {@code --mcp-config} exactly when
     * {@code advertiseMcpConfig}; everything else is held constant so only the
     * one capability under test varies.
     */
    private ClaudeAgentProvider provider(Path dir, boolean advertiseMcpConfig) throws IOException {
        Hosts.assumePosixShell();
        Path stub = dir.resolve("claude");
        Files.writeString(stub, """
                #!/bin/sh
                if [ "$1" = "--version" ]; then
                  echo "1.2.3 (Claude Code)"
                  exit 0
                fi
                if [ "$1" = "--help" ]; then
                  echo "Usage: claude [options]"
                  echo "  --resume [sessionId]  Resume a session"
                """
                + (advertiseMcpConfig ? "  echo \"  --mcp-config <file>   Load MCP servers\"\n" : "")
                + """
                  exit 0
                fi
                exit 1
                """);
        assertTrue(stub.toFile().setExecutable(true));
        ClaudeAgentProvider provider = new ClaudeAgentProvider(new ClaudeExecutableLocator(stub));
        provider.init(new AgentContext(dir, dir.resolve("activity"),
                Executors.newVirtualThreadPerTaskExecutor()));
        return provider;
    }

    private static CreateContext create(Optional<McpAccess> mcp) {
        return new CreateContext("my session", "sid-1", Path.of("/tmp"), Optional.empty(), mcp);
    }

    /** Neither id nor name, so the resume builder takes its bare {@code --resume} branch. */
    private static ResumeContext resume(Optional<McpAccess> mcp) {
        return new ResumeContext(Optional.empty(), Optional.empty(), Path.of("/tmp"), Optional.empty(), mcp);
    }

    @Test
    void createCommandCarriesTheMcpConfigFlag(@TempDir Path dir) throws IOException {
        String command = provider(dir, true).buildCreateCommand(create(SOME_MCP)).command();

        assertTrue(command.contains("--mcp-config '/base/mcp/abc.json'"), command);
    }

    @Test
    void resumeCommandCarriesTheMcpConfigFlagToo(@TempDir Path dir) throws IOException {
        String command = provider(dir, true).buildResumeCommand(resume(SOME_MCP)).command();

        assertTrue(command.contains("--mcp-config '/base/mcp/abc.json'"), command);
    }

    @Test
    void anUnsupportedFlagIsOmittedRatherThanFailingTheLaunch(@TempDir Path dir) throws IOException {
        String command = provider(dir, false).buildCreateCommand(create(SOME_MCP)).command();

        assertFalse(command.contains("--mcp-config"), command);
    }

    @Test
    void noConfigFileMeansNoFlag(@TempDir Path dir) throws IOException {
        String command = provider(dir, true).buildCreateCommand(create(NO_MCP)).command();

        assertFalse(command.contains("--mcp-config"), command);
    }

    /**
     * No {@code --strict-mcp-config}: that would suppress the user's own MCP
     * servers, and Drydock's tools add to their setup rather than replacing it.
     */
    @Test
    void theUsersOwnMcpServersAreNotSuppressed(@TempDir Path dir) throws IOException {
        ClaudeAgentProvider provider = provider(dir, true);

        assertFalse(provider.buildCreateCommand(create(SOME_MCP)).command().contains("--strict-mcp-config"));
        assertFalse(provider.buildResumeCommand(resume(SOME_MCP)).command().contains("--strict-mcp-config"));
    }

    @Test
    void aPathWithSpacesIsQuoted(@TempDir Path dir) throws IOException {
        Path spaced = Path.of("/Users/me/Application Support/drydock/mcp/abc.json");
        String command = provider(dir, true).buildCreateCommand(create(Optional.of(
                new McpAccess("http://127.0.0.1:51234/mcp", "tok-abc", Optional.of(spaced))))).command();

        assertTrue(command.contains("'/Users/me/Application Support/drydock/mcp/abc.json'"), command);
    }

    /**
     * Remote sessions get no MCP config: {@code claude} runs on the remote
     * host and cannot reach this machine's loopback address. Asserted even
     * though the caller already declines to mint one for a remote launch --
     * the builder's remote early-return is the second, independent guarantee.
     */
    @Test
    void remoteCommandsCarryNoLocalConfigPath(@TempDir Path dir) throws IOException {
        ClaudeAgentProvider provider = provider(dir, true);
        Optional<SshRemote> remote = Optional.of(new SshRemote("build-box", "/srv/repo"));

        String create = provider.buildCreateCommand(
                new CreateContext("my session", "sid-1", Path.of("/tmp"), remote, SOME_MCP)).command();
        String resume = provider.buildResumeCommand(
                new ResumeContext(Optional.empty(), Optional.empty(), Path.of("/tmp"), remote, SOME_MCP)).command();

        assertFalse(create.contains("--mcp-config"), create);
        assertFalse(create.contains("/base/mcp/abc.json"), create);
        assertFalse(resume.contains("--mcp-config"), resume);
        assertFalse(resume.contains("/base/mcp/abc.json"), resume);
        assertTrue(create.contains("LANG=en_US.UTF-8"), create);
        assertTrue(resume.contains("LANG=en_US.UTF-8"), resume);
        assertTrue(create.contains("CLAUDE_CODE_NO_FLICKER=1"), create);
        assertTrue(resume.contains("CLAUDE_CODE_NO_FLICKER=1"), resume);
    }

    private static final StdioMcpServer IDE = new StdioMcpServer("jetbrains", "/jbr/bin/java",
            List.of("-cp", "/ide/lib/a.jar:/ide/lib/b.jar", "com.intellij.mcpserver.stdio.McpStdioRunnerKt"),
            Map.of("IJ_MCP_SERVER_PORT", "64342", "IJ_MCP_SERVER_PROJECT_PATH", "/wt/repo-task"));

    /** The JSON Claude is handed inline, parsed back out of the shell-quoted argument. */
    private static JsonValue.JsonObject inlineConfig(String command) throws Exception {
        String marker = "--mcp-config '";
        int start = command.indexOf(marker);
        assertTrue(start >= 0, command);
        int from = start + marker.length();
        String json = command.substring(from, command.indexOf('\'', from));
        return (JsonValue.JsonObject) JsonParser.parse(json);
    }

    private static void assertIdeServer(JsonValue.JsonObject config) {
        JsonValue.JsonObject servers = (JsonValue.JsonObject) config.get("mcpServers");
        JsonValue.JsonObject server = (JsonValue.JsonObject) servers.get("jetbrains");
        assertEquals("/jbr/bin/java", ((JsonValue.JsonString) server.get("command")).value());
        assertEquals(List.of("-cp", "/ide/lib/a.jar:/ide/lib/b.jar", "com.intellij.mcpserver.stdio.McpStdioRunnerKt"),
                ((JsonValue.JsonArray) server.get("args")).elements().stream()
                        .map(element -> ((JsonValue.JsonString) element).value()).toList());
        JsonValue.JsonObject env = (JsonValue.JsonObject) server.get("env");
        assertEquals("64342", ((JsonValue.JsonString) env.get("IJ_MCP_SERVER_PORT")).value());
        assertEquals("/wt/repo-task", ((JsonValue.JsonString) env.get("IJ_MCP_SERVER_PROJECT_PATH")).value());
    }

    @Test
    void createCommandHandsTheStdioServersOverAsAnInlineConfig(@TempDir Path dir) throws Exception {
        String command = provider(dir, true)
                .buildCreateCommand(create(NO_MCP).withStdioMcpServers(List.of(IDE))).command();

        assertIdeServer(inlineConfig(command));
    }

    @Test
    void resumeCommandHandsTheStdioServersOverToo(@TempDir Path dir) throws Exception {
        String command = provider(dir, true)
                .buildResumeCommand(resume(NO_MCP).withStdioMcpServers(List.of(IDE))).command();

        assertIdeServer(inlineConfig(command));
    }

    @Test
    void stdioServersNeedTheAdvertisedFlag(@TempDir Path dir) throws IOException {
        String command = provider(dir, false)
                .buildCreateCommand(create(NO_MCP).withStdioMcpServers(List.of(IDE))).command();

        assertFalse(command.contains("--mcp-config"), command);
    }

    @Test
    void remoteCommandsCarryNoStdioServers(@TempDir Path dir) throws IOException {
        Optional<SshRemote> remote = Optional.of(new SshRemote("build-box", "/srv/repo"));
        String command = provider(dir, true).buildCreateCommand(
                new CreateContext("my session", "sid-1", Path.of("/tmp"), remote, NO_MCP)
                        .withStdioMcpServers(List.of(IDE))).command();

        assertFalse(command.contains("--mcp-config"), command);
    }

    private static final Optional<SshRemote> BOX = Optional.of(new SshRemote("box", "/srv/repo"));
    private static final RemotePersistence PERSISTENCE = new RemotePersistence(new ManagedSessionId(
            UUID.fromString("00000000-0000-0000-0000-000000000001")), Map.of());
    private static final RemoteLaunchSupport.ReviewConnection REVIEW = new RemoteLaunchSupport.ReviewConnection(
            "/home/u/.drydock/mcp/s1.json", "mcp-1", "launch-1");
    private static final RemoteLaunchSupport.WorkflowAccess WORKFLOW = new RemoteLaunchSupport.WorkflowAccess(
            List.of("/home/u/.drydock/ns/s1"));

    private static CreateContext persistentCreate() {
        return new CreateContext("my session", "sid-1", Path.of("/tmp"), BOX, NO_MCP)
                .withPersistence(PERSISTENCE);
    }

    private static ResumeContext persistentResume(Optional<String> id) {
        return new ResumeContext(id, Optional.empty(), Path.of("/tmp"), BOX, NO_MCP)
                .withPersistence(PERSISTENCE);
    }

    private static RemoteLaunchSupport support(boolean review, boolean workflow) {
        return new RemoteLaunchSupport(review ? Optional.of(REVIEW) : Optional.empty(),
                workflow ? Optional.of(WORKFLOW) : Optional.empty(), List.of());
    }

    @Test
    void persistentRemoteArmsRenderEachSupportComponentIndependently(@TempDir Path dir) throws IOException {
        // The stub advertises no --mcp-config: host capabilities are no remote evidence.
        ClaudeAgentProvider provider = provider(dir, false);
        for (boolean review : new boolean[] {false, true}) {
            for (boolean workflow : new boolean[] {false, true}) {
                RemoteLaunchSupport s = support(review, workflow);
                String create = provider.buildCreateCommand(persistentCreate().withRemoteLaunchSupport(s)).command();
                String resume = provider.buildResumeCommand(
                        persistentResume(Optional.of("conv-1")).withRemoteLaunchSupport(s)).command();
                for (String command : List.of(create, resume)) {
                    // The agent exec is quoted again by the ssh/tmux wrapper, so assert on flag and path text.
                    assertEquals(review, command.contains("--mcp-config") && command.contains("/home/u/.drydock/mcp/s1.json"), command);
                    assertEquals(workflow, command.contains("--add-dir") && command.contains("/home/u/.drydock/ns/s1"), command);
                    assertFalse(command.contains("--plugin-dir"), command);
                }
                assertTrue(create.contains("--session-id"), create);
                assertTrue(resume.contains("--resume"), resume);
                assertTrue(resume.contains("conv-1"), resume);
            }
        }
    }

    @Test
    void persistentRemoteWithoutSupportKeepsNoMcpOrAddDir(@TempDir Path dir) throws IOException {
        ClaudeAgentProvider provider = provider(dir, true);
        String create = provider.buildCreateCommand(persistentCreate()).command();
        String resume = provider.buildResumeCommand(persistentResume(Optional.of("conv-1"))).command();
        assertFalse(create.contains("--mcp-config") || create.contains("--add-dir"), create);
        assertFalse(resume.contains("--mcp-config") || resume.contains("--add-dir"), resume);
    }

    @Test
    void persistentResumeRefusesEmptyConversationIdEvenWithSupport(@TempDir Path dir) throws IOException {
        ClaudeAgentProvider provider = provider(dir, true);
        RemoteLaunchSupport s = support(true, true);
        assertFalse(provider.buildResumeCommand(
                persistentResume(Optional.empty()).withRemoteLaunchSupport(s)).supported());
        assertFalse(provider.buildResumeCommand(
                persistentResume(Optional.of(" ")).withRemoteLaunchSupport(s)).supported());
    }
}
