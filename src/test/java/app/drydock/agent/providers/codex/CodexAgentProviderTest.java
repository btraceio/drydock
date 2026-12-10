package app.drydock.agent.providers.codex;

import app.drydock.agent.api.AgentContext;
import app.drydock.agent.api.AgentKind;
import app.drydock.agent.api.CreateContext;
import app.drydock.agent.api.LaunchPlan;
import app.drydock.agent.api.LaunchResources;
import app.drydock.agent.api.LocalWorkflowAccess;
import app.drydock.agent.api.McpAccess;
import app.drydock.agent.api.McpDelivery;
import app.drydock.agent.api.ResumeContext;
import app.drydock.agent.api.SessionIdStrategy;
import app.drydock.agent.api.StdioMcpServer;
import app.drydock.agent.providers.codex.internal.CodexExecutableLocator;
import app.drydock.domain.SshRemote;
import app.drydock.testing.Hosts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ForkJoinPool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodexAgentProviderTest {

    private CodexAgentProvider provider() {
        CodexAgentProvider p = new CodexAgentProvider(new CodexExecutableLocator(Path.of("/nonexistent/codex").toAbsolutePath()));
        p.init(new AgentContext(Path.of("/tmp").toAbsolutePath(), Path.of("/tmp/activity").toAbsolutePath(), ForkJoinPool.commonPool()));
        return p;
    }

    @Test
    void identity() {
        CodexAgentProvider p = provider();
        assertEquals(AgentKind.CODEX, p.kind());
        assertEquals("Codex", p.displayName());
        assertEquals(SessionIdStrategy.DISCOVERED, p.idStrategy());
    }

    @Test
    void createCarriesNoIdAndNoSettings() {
        LaunchPlan plan = provider().buildCreateCommand(
                new CreateContext("Session 1", "ignored-uuid", Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty()));
        assertTrue(plan.supported());
        assertFalse(plan.sessionIdUsed());
        assertTrue(plan.command().endsWith("codex --sandbox danger-full-access"),
                plan.command());   // env-scrub prefix (if any) + the explicit sandbox; no id, no --settings
    }

    @Test
    void createCarriesThePickedStartingModel() {
        LaunchPlan plan = provider().buildCreateCommand(new CreateContext("Session 1", "ignored-uuid",
                Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty(), Optional.of("gpt-5.2-codex"), false, false,
                Optional.empty(), List.of()));
        assertTrue(plan.command().contains(" -m 'gpt-5.2-codex'"), plan.command());
    }

    @Test
    void createWithoutAModelOmitsTheModelFlag() {
        LaunchPlan plan = provider().buildCreateCommand(new CreateContext("Session 1", "ignored-uuid",
                Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty(), Optional.empty(), false, false,
                Optional.empty(), List.of()));
        assertFalse(plan.command().contains(" -m "), plan.command());
    }

    @Test
    void modelSuggestionsAreEmpty() {
        // codex has no model-listing command and names no aliases; the picker
        // offers only remembered models and free text.
        assertTrue(provider().modelSuggestions().isEmpty());
    }

    @Test
    void aReadOnlySessionRunsInCodexSandbox() {
        LaunchPlan plan = provider().buildCreateCommand(
                new CreateContext("Session 1", "ignored-uuid", Path.of("/repo").toAbsolutePath(), Optional.empty(),
                        Optional.empty(), false, true));
        assertTrue(plan.command().endsWith("codex --sandbox read-only"), plan.command());
        assertTrue(provider().enforcesReadOnly(),
                "the sandbox is a first-class CLI option, not a probed flag");
    }

    @Test
    void aReadOnlyResumeKeepsTheSandboxAndKeepsItGlobal() {
        // Before the subcommand, like the -c overrides: the option is parsed
        // as a global one, and codex resume rejects nothing there (verified
        // against the installed CLI in both forms).
        LaunchPlan plan = provider().buildResumeCommand(
                new ResumeContext(Optional.of("019f9072-abc"), Optional.empty(), Path.of("/repo").toAbsolutePath(),
                        Optional.empty(), Optional.empty(), false, true));
        assertTrue(plan.command().endsWith("codex --sandbox read-only resume '019f9072-abc'"), plan.command());
    }

    @Test
    void aWritingSessionExplicitlyRunsWithFullAccess() {
        // Codex's default sandbox (the user config's sandbox_mode) seats the
        // agent under a Seatbelt profile without an mDNSResponder mach-lookup
        // rule, which breaks getaddrinfo for every tool that resolves through
        // the system resolver -- so drydock does not leave the sandbox choice
        // to the config.
        LaunchPlan plan = provider().buildCreateCommand(
                new CreateContext("Session 1", "ignored-uuid", Path.of("/repo").toAbsolutePath(), Optional.empty(),
                        Optional.empty(), false, false));
        assertTrue(plan.command().endsWith("codex --sandbox danger-full-access"), plan.command());
    }

    @Test
    void resumeByIdWhenKnown() {
        LaunchPlan plan = provider().buildResumeCommand(
                new ResumeContext(Optional.of("019f9072-abc"), Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty()));
        assertTrue(plan.command().endsWith(
                "codex --sandbox danger-full-access resume '019f9072-abc'"), plan.command());
    }

    @Test
    void resumeUsesPickerWhenIdUnknown() {
        LaunchPlan plan = provider().buildResumeCommand(
                new ResumeContext(Optional.empty(), Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty()));
        assertTrue(plan.command().endsWith("codex --sandbox danger-full-access resume"));   // picker; never --last
    }

    @Test
    void transferSummaryUsesExecResumeWithTheExactConversation(@TempDir Path dir) throws Exception {
        Path executable = Files.writeString(dir.resolve("codex"), "#!/bin/sh\n");
        assertTrue(executable.toFile().setExecutable(true));
        CodexAgentProvider provider = new CodexAgentProvider(new CodexExecutableLocator(executable));
        provider.init(new AgentContext(dir, dir.resolve("activity"), ForkJoinPool.commonPool()));

        assertEquals(List.of("/usr/bin/env", "-u", "CODEX_SANDBOX", "-u",
                        "CODEX_SANDBOX_NETWORK_DISABLED", executable.toString(), "exec",
                        "--sandbox", "read-only", "resume", "conversation-42", "summarize"),
                provider.buildTransferSummaryCommand(dir, "conversation-42", "summarize").orElseThrow());
    }

    @Test
    void headlessWriteUsesWorkspaceWriteAndTheBabysitDirectoryOnlyAfterCapabilityProbe(@TempDir Path dir)
            throws Exception {
        Hosts.assumePosixShell();
        Path executable = writeExecutable(dir, "if [ \"$1\" = exec ] && [ \"$2\" = --help ]; then\n"
                + "  printf '%s\\n' '--add-dir workspace-write'\n"
                + "  exit 0\n"
                + "fi\nexit 1\n");
        CodexAgentProvider provider = new CodexAgentProvider(new CodexExecutableLocator(executable));
        Path sharedDirectory = dir.resolve("babysit data");

        List<String> command = provider.buildHeadlessWriteCommand(dir, sharedDirectory, "conversation-42", "read the delta")
                .orElseThrow();
        assertEquals(List.of("/usr/bin/env", "-u", "CODEX_SANDBOX", "-u",
                        "CODEX_SANDBOX_NETWORK_DISABLED", executable.toString(), "exec",
                        "--sandbox", "workspace-write", "--add-dir", sharedDirectory.toAbsolutePath().normalize().toString(),
                        "resume", "conversation-42", "read the delta"), command);
        assertTrue(command.indexOf("--sandbox") < command.indexOf("resume"), command.toString());
        assertTrue(command.indexOf("--add-dir") < command.indexOf("resume"), command.toString());
        assertFalse(command.contains("danger-full-access"), command.toString());
    }

    @Test
    void headlessWriteIsUnavailableWhenARequiredCapabilityIsMissingOrHelpFails(@TempDir Path dir) throws Exception {
        Hosts.assumePosixShell();
        Path missing = writeExecutable(dir, "if [ \"$1\" = exec ] && [ \"$2\" = --help ]; then\n"
                + "  printf '%s\\n' '--add-dir'\n"
                + "  exit 0\n"
                + "fi\nexit 1\n");
        CodexAgentProvider missingProvider = new CodexAgentProvider(new CodexExecutableLocator(missing));
        assertTrue(missingProvider.buildHeadlessWriteCommand(dir, dir.resolve("babysit"), "id", "prompt").isEmpty());

        Path nonzero = writeExecutable(dir, "if [ \"$1\" = exec ] && [ \"$2\" = --help ]; then\n"
                + "  printf '%s\\n' '--add-dir workspace-write'\n"
                + "  exit 7\n"
                + "fi\nexit 1\n");
        CodexAgentProvider nonzeroProvider = new CodexAgentProvider(new CodexExecutableLocator(nonzero));
        assertTrue(nonzeroProvider.buildHeadlessWriteCommand(dir, dir.resolve("babysit"), "id", "prompt").isEmpty());
    }

    @Test
    void definiteCapabilityResultsAreCachedButTransientProbeFailuresCanBeRetried(@TempDir Path dir) throws Exception {
        Hosts.assumePosixShell();
        Path count = dir.resolve("probe-count");
        String quotedCount = "'" + count.toString().replace("'", "'\\''") + "'";
        Path executable = writeExecutable(dir, "if [ \"$1\" = exec ] && [ \"$2\" = --help ]; then\n"
                + "  printf x >> " + quotedCount + "\n"
                + "  printf '%s\\n' '--add-dir workspace-write'\n"
                + "  exit 0\n"
                + "fi\nexit 1\n");
        CodexAgentProvider provider = new CodexAgentProvider(new CodexExecutableLocator(executable));
        assertTrue(provider.buildHeadlessWriteCommand(dir, dir.resolve("babysit"), "id", "prompt").isPresent());
        assertTrue(provider.buildHeadlessWriteCommand(dir, dir.resolve("babysit"), "id", "prompt").isPresent());
        assertEquals("x", Files.readString(count), "the definite supported result is cached");

        Path retryExecutable = writeExecutable(dir.resolve("retry"), "head -c 262145 /dev/zero\n");
        CodexAgentProvider retryProvider = new CodexAgentProvider(new CodexExecutableLocator(retryExecutable));
        assertTrue(retryProvider.buildHeadlessWriteCommand(dir, dir.resolve("babysit"), "id", "prompt").isEmpty());
        writeExecutable(dir.resolve("retry"), "if [ \"$1\" = exec ] && [ \"$2\" = --help ]; then\n"
                + "  printf '%s\\n' '--add-dir workspace-write'\n"
                + "  exit 0\n"
                + "fi\nexit 1\n");
        assertTrue(retryProvider.buildHeadlessWriteCommand(dir, dir.resolve("babysit"), "id", "prompt").isPresent(),
                "an output-limit failure is transient and must not be cached");
    }

    private static Path writeExecutable(Path directory, String body) throws Exception {
        Files.createDirectories(directory);
        Path executable = directory.resolve("codex");
        Files.writeString(executable, "#!/bin/sh\n" + body);
        assertTrue(executable.toFile().setExecutable(true));
        return executable;
    }

    @Test
    void remoteIsUnsupported() {
        // A remote CreateContext yields an unsupported plan (Codex declines remote).
        LaunchPlan plan = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.of(new SshRemote("host", "/remote/path")), Optional.empty()));
        assertFalse(plan.supported());
        assertFalse(provider().probeCapabilities().supportsRemote());
    }

    @Test
    void activityAndRemoteDeclinedButConversationsAndDiscoveryPresent() {
        CodexAgentProvider p = provider();
        assertTrue(p.activity().isEmpty());
        assertTrue(p.conversations().isPresent());
        assertTrue(p.idDiscovery().isPresent());
    }

    // ---- drydock's MCP tools, delivered on the command line ------------------

    private static final Path TOKEN_FILE = Path.of("/state/mcp/s.token").toAbsolutePath();

    private static final Optional<McpAccess> SOME_MCP = Optional.of(
            new McpAccess("http://127.0.0.1:51234/mcp", "tok-abc", Optional.of(TOKEN_FILE)));

    @Test
    void takesItsMcpAccessOnTheCommandLine() {
        assertEquals(McpDelivery.COMMAND_LINE, provider().mcpDelivery());
    }

    @Test
    void createCarriesTheEndpointAsAConfigOverride() {
        LaunchPlan plan = provider().buildCreateCommand(
                new CreateContext("Session 1", "ignored-uuid", Path.of("/repo").toAbsolutePath(), Optional.empty(), SOME_MCP));

        assertTrue(plan.command().contains(
                "-c 'mcp_servers.drydock.url=\"http://127.0.0.1:51234/mcp\"'"), plan.command());
        assertTrue(plan.command().contains(
                "-c 'mcp_servers.drydock.env_http_headers={\"X-Drydock-Session-Token\"=\"DRYDOCK_SESSION_TOKEN\"}'"),
                plan.command());
    }

    /**
     * The token must never appear in the command, in any form. On macOS
     * another user can read a process's argv via {@code ps} but not its
     * environment -- and the command is not just the agent's argv: libghostty
     * runs it under a long-lived {@code login} parent whose own argv keeps the
     * whole string for the life of the session. A live fork run found the
     * token still readable there 21 seconds after launch. So the command names
     * the file and the shell reads it at exec time.
     */
    @Test
    void theTokenNeverAppearsInTheCommandInAnyForm() {
        String command = provider().buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(), Optional.empty(), SOME_MCP)).command();

        assertFalse(command.contains("tok-abc"), command);
        assertTrue(command.startsWith("env "), command);
        assertTrue(command.contains("DRYDOCK_SESSION_TOKEN=\"$(cat '" + TOKEN_FILE + "')\""), command);
        assertFalse(command.contains("-c 'mcp_servers.drydock.http_headers"), command);
    }

    /**
     * The guard rather than an expected path: SessionManager always mints the
     * file when MCP is wired. If it ever did not, the session must launch
     * without drydock's tools rather than with the token inlined.
     */
    @Test
    void mcpAccessWithNoCredentialFileYieldsNoOverridesRatherThanAnInlinedToken() {
        Optional<McpAccess> fileless = Optional.of(
                new McpAccess("http://127.0.0.1:51234/mcp", "tok-abc", Optional.empty()));

        String command = provider().buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(), Optional.empty(), fileless)).command();

        assertFalse(command.contains("tok-abc"), command);
        assertFalse(command.contains("mcp_servers"), command);
        assertTrue(command.endsWith("codex --sandbox danger-full-access"), command);
    }

    @Test
    void theOverridesPrecedeTheSubcommandSoCodexParsesThemAsGlobalOptions() {
        LaunchPlan plan = provider().buildResumeCommand(
                new ResumeContext(Optional.of("019f9072-abc"), Optional.empty(), Path.of("/repo").toAbsolutePath(),
                        Optional.empty(), SOME_MCP));

        assertTrue(plan.command().indexOf("-c 'mcp_servers") < plan.command().indexOf("resume"),
                plan.command());
        assertTrue(plan.command().endsWith("resume '019f9072-abc'"), plan.command());
    }

    @Test
    void resumeWithoutAnIdStillCarriesTheOverrides() {
        LaunchPlan plan = provider().buildResumeCommand(
                new ResumeContext(Optional.empty(), Optional.empty(), Path.of("/repo").toAbsolutePath(),
                        Optional.empty(), SOME_MCP));

        assertTrue(plan.command().contains("mcp_servers.drydock.url"), plan.command());
        // Still the cwd-filtered picker, never --last -- the overrides sit
        // between "codex" and "resume", so this no longer ends "codex resume".
        assertTrue(plan.command().endsWith(" resume"), plan.command());
        assertFalse(plan.command().contains("--last"), plan.command());
    }

    @Test
    void noMcpAccessMeansNoOverridesAtAll() {
        LaunchPlan plan = provider().buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty()));

        assertFalse(plan.command().contains("mcp_servers"), plan.command());
        assertTrue(plan.command().endsWith("codex --sandbox danger-full-access"), plan.command());
    }

    @Test
    void aTokenWithShellMetacharactersCannotInjectBecauseItIsNeverRendered() {
        Optional<McpAccess> nasty = Optional.of(
                new McpAccess("http://127.0.0.1:1/mcp", "a'b;rm -rf /", Optional.of(TOKEN_FILE)));

        String command = provider().buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(), Optional.empty(), nasty)).command();

        assertFalse(command.contains("rm -rf"), command);
    }

    @Test
    void anEndpointWithTomlMetacharactersIsEscapedNotInjected() {
        // The URL still goes through TOML, so a quote in it must stay inside
        // the string rather than ending it.
        Optional<McpAccess> nasty = Optional.of(
                new McpAccess("http://h/\"x\\y", "tok", Optional.of(TOKEN_FILE)));

        String command = provider().buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(), Optional.empty(), nasty)).command();

        assertTrue(command.contains("\\\"x\\\\y"), command);
    }

    @Test
    void aRemoteContextStaysUnsupportedEvenWithMcpAccess() {
        LaunchPlan plan = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.of(new SshRemote("host", "/remote/path")), SOME_MCP));

        assertFalse(plan.supported());
    }

    @Test
    void theInitialPromptUsesCodexDocumentedPositionalPrompt() {
        String without = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty(), false, false)).command();
        String with = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty(), false, false, Optional.of("Add a farewell method"))).command();
        assertEquals(without + " -- 'Add a farewell method'", with);
    }

    private static final StdioMcpServer IDE = new StdioMcpServer("jetbrains", "/jbr/bin/java",
            List.of("-cp", "/ide/lib/a.jar:/ide/lib/b.jar", "com.intellij.mcpserver.stdio.McpStdioRunnerKt"),
            Map.of("IJ_MCP_SERVER_PROJECT_PATH", "/wt/repo-task", "IJ_MCP_SERVER_PORT", "64342"));

    private static final String IDE_OVERRIDES =
            " -c 'mcp_servers.jetbrains.command=\"/jbr/bin/java\"'"
            + " -c 'mcp_servers.jetbrains.args=[\"-cp\", \"/ide/lib/a.jar:/ide/lib/b.jar\","
            + " \"com.intellij.mcpserver.stdio.McpStdioRunnerKt\"]'"
            + " -c 'mcp_servers.jetbrains.env={\"IJ_MCP_SERVER_PORT\"=\"64342\","
            + " \"IJ_MCP_SERVER_PROJECT_PATH\"=\"/wt/repo-task\"}'";

    @Test
    void createCarriesStdioServersAsConfigOverrides() {
        String command = provider().buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty())
                        .withStdioMcpServers(List.of(IDE))).command();

        assertTrue(command.endsWith(IDE_OVERRIDES), command);
    }

    @Test
    void resumeCarriesStdioServersBeforeTheSubcommand() {
        String command = provider().buildResumeCommand(
                new ResumeContext(Optional.of("019f9072-abc"), Optional.empty(), Path.of("/repo").toAbsolutePath(),
                        Optional.empty(), Optional.empty()).withStdioMcpServers(List.of(IDE))).command();

        assertTrue(command.endsWith(IDE_OVERRIDES + " resume '019f9072-abc'"), command);
    }

    // ---- resume prompt: rendered after "--", only on a pinned id ----------

    private static ResumeContext resumeWithPrompt(Optional<String> id, boolean readOnly, Optional<McpAccess> mcp,
                                                  Optional<String> prompt) {
        return new ResumeContext(id, Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.empty(), mcp,
                false, readOnly, List.of(), prompt);
    }

    @Test
    void resumeWithAPinnedIdCarriesThePromptAfterEndOfOptions() {
        String command = provider().buildResumeCommand(resumeWithPrompt(Optional.of("019f9072-abc"), false,
                Optional.empty(), Optional.of("Pick up where you left off."))).command();
        assertTrue(command.endsWith(
                "codex --sandbox danger-full-access resume '019f9072-abc' -- 'Pick up where you left off.'"),
                command);
    }

    @Test
    void aDashLeadingResumePromptIsAPromptNotAnOption() {
        String command = provider().buildResumeCommand(resumeWithPrompt(Optional.of("019f9072-abc"), false,
                Optional.empty(), Optional.of("--continue the task"))).command();
        assertTrue(command.endsWith("resume '019f9072-abc' -- '--continue the task'"), command);
        assertTrue(command.indexOf(" -- ") > command.indexOf("resume '019f9072-abc'"), command);
    }

    @Test
    void thePickerNeverCarriesTheResumePrompt() {
        String command = provider().buildResumeCommand(resumeWithPrompt(Optional.empty(), false,
                Optional.empty(), Optional.of("Pick up where you left off."))).command();
        assertTrue(command.endsWith("codex --sandbox danger-full-access resume"), command);
        assertFalse(command.contains(" -- "), command);
        assertFalse(command.contains("Pick up"), command);
        assertFalse(command.contains("--last"), command);
    }

    @Test
    void aPinnedResumeWithoutAPromptEndsAtTheId() {
        for (Optional<String> prompt : List.of(Optional.<String>empty(), Optional.of("   "))) {
            String command = provider().buildResumeCommand(resumeWithPrompt(Optional.of("019f9072-abc"), false,
                    Optional.empty(), prompt)).command();
            assertTrue(command.endsWith("resume '019f9072-abc'"), command);
            assertFalse(command.contains(" -- "), command);
        }
    }

    @Test
    void aReadOnlyResumeWithAPromptKeepsTheSandboxGlobal() {
        String command = provider().buildResumeCommand(resumeWithPrompt(Optional.of("019f9072-abc"), true,
                Optional.empty(), Optional.of("p"))).command();
        assertTrue(command.endsWith("codex --sandbox read-only resume '019f9072-abc' -- 'p'"), command);
    }

    @Test
    void theOverridesStayBeforeTheSubcommandWhenAPromptIsCarried() {
        String command = provider().buildResumeCommand(resumeWithPrompt(Optional.of("019f9072-abc"), false,
                SOME_MCP, Optional.of("p"))).command();
        assertTrue(command.indexOf("-c 'mcp_servers") < command.indexOf(" resume "), command);
        assertTrue(command.endsWith("resume '019f9072-abc' -- 'p'"), command);
    }

    // ---- extra working directories (LaunchResources) -----------------------

    /** The env prefix every codex command starts with (the scrubbed sandbox vars). */
    private static final String CODEX_ENV = "env -u CODEX_SANDBOX -u CODEX_SANDBOX_NETWORK_DISABLED ";

    /** One plain extra directory, the minimal request. */
    private static final LaunchResources ONE_DIR = new LaunchResources(
            List.of(Path.of("/wt/prereq").toAbsolutePath()), Optional.empty());

    /** A double quote for the embedded-quote case, where the host's file names may hold one. */
    private static final String DQ = Hosts.fileNameQuote();

    /** Three extra directories whose paths carry a space, an embedded quote, and a leading dash. */
    private static final LaunchResources NASTY_DIRS = new LaunchResources(List.of(
            Path.of("/wt/prereq one").toAbsolutePath(), Path.of("/wt/it's " + DQ + "quoted" + DQ + " wt").toAbsolutePath(), Path.of("/-lead-dash/wt").toAbsolutePath()),
            Optional.empty());

    /** The shell-quoted add-dir arguments NASTY_DIRS must render as. */
    private static final String NASTY_ADD_DIRS = " --add-dir '" + Path.of("/wt/prereq one").toAbsolutePath() + "' --add-dir '"
            + Path.of("/wt").toAbsolutePath() + File.separator + "it'\\''s " + DQ + "quoted" + DQ + " wt'"
            + " --add-dir '" + Path.of("/-lead-dash/wt").toAbsolutePath() + "'";

    /**
     * Each requested extra working directory is one safely quoted
     * {@code --add-dir} option (CodexAgentProvider.addDirFlags): a space
     * stays one argument, an embedded quote is escaped the POSIX way, and a
     * dash-leading path stays an option value, never prompt text.
     */
    @Test
    void createRendersEachExtraDirectoryAsAQuotedAddDir() {
        String command = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty(), Optional.empty(), false, false, Optional.empty(), List.of())
                .withLaunchResources(NASTY_DIRS)).command();
        assertEquals(CODEX_ENV + "codex --sandbox danger-full-access" + NASTY_ADD_DIRS, command);
    }

    /**
     * The add-dir options are rendered in the global-option slot, before the
     * {@code --} positional prompt, so the prompt stays last and a
     * dash-leading prompt stays prompt text.
     */
    @Test
    void createPutsExtraDirectoriesBeforeThePositionalPrompt() {
        String command = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty(), Optional.empty(), false, false,
                Optional.of("--fix the parser"), List.of()).withLaunchResources(ONE_DIR)).command();
        assertEquals(CODEX_ENV + "codex --sandbox danger-full-access --add-dir '" + Path.of("/wt/prereq").toAbsolutePath() + "'"
                + " -- '--fix the parser'", command);
    }

    /**
     * Like {@code --sandbox} and the {@code -c} overrides, each add-dir
     * lands before the {@code resume} subcommand so codex parses it as a
     * global option; the positional prompt, when carried, still goes last.
     */
    @Test
    void resumeRendersExtraDirectoriesAsGlobalOptionsBeforeTheSubcommand() {
        String bare = provider().buildResumeCommand(new ResumeContext(Optional.of("019f9072-abc"),
                Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty())
                .withLaunchResources(NASTY_DIRS)).command();
        assertEquals(CODEX_ENV + "codex --sandbox danger-full-access" + NASTY_ADD_DIRS
                + " resume '019f9072-abc'", bare);

        String prompted = provider().buildResumeCommand(new ResumeContext(Optional.of("019f9072-abc"),
                Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty(), false, false,
                List.of(), Optional.of("--continue the task")).withLaunchResources(ONE_DIR)).command();
        assertEquals(CODEX_ENV + "codex --sandbox danger-full-access --add-dir '" + Path.of("/wt/prereq").toAbsolutePath() + "'"
                + " resume '019f9072-abc' -- '--continue the task'", prompted);
    }

    /** Duplicates collapse to the first occurrence, in first-occurrence order. */
    @Test
    void createCollapsesDuplicateDirectoriesKeepingFirstOccurrenceOrder() {
        LaunchResources dups = new LaunchResources(List.of(Path.of("/wt/a").toAbsolutePath(), Path.of("/wt/b").toAbsolutePath(),
                Path.of("/wt/a").toAbsolutePath(), Path.of("/wt/c").toAbsolutePath(), Path.of("/wt/b").toAbsolutePath()), Optional.empty());
        String command = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty(), Optional.empty(), false, false, Optional.empty(), List.of())
                .withLaunchResources(dups)).command();
        assertEquals(CODEX_ENV + "codex --sandbox danger-full-access --add-dir '" + Path.of("/wt/a").toAbsolutePath() + "'"
                + " --add-dir '" + Path.of("/wt/b").toAbsolutePath() + "' --add-dir '" + Path.of("/wt/c").toAbsolutePath() + "'", command);
        // Exactly three flags: no duplicate ever reaches the command line.
        assertEquals(3, command.split(" --add-dir ", -1).length - 1, command);
    }

    /**
     * A launch that requests no extra directories keeps exactly today's
     * command, byte for byte: an absent {@link LaunchResources}, an empty
     * one, and one carrying only the task-guidance location all render the
     * same command (CodexAgentProvider.addDirFlags returns "" for all
     * three).
     */
    @Test
    void createAndResumeWithoutExtraDirectoriesKeepTodayExactCommand() {
        String bareCreate = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty())).command();
        String emptyCreate = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty(), Optional.empty(), false, false, Optional.empty(), List.of())
                .withLaunchResources(new LaunchResources(List.of(), Optional.empty()))).command();
        String guidanceOnlyCreate = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty(), Optional.empty(), false, false, Optional.empty(), List.of())
                .withLaunchResources(new LaunchResources(List.of(), Optional.of(Path.of("/guidance").toAbsolutePath()))))
                .command();
        assertEquals(CODEX_ENV + "codex --sandbox danger-full-access", bareCreate);
        assertEquals(bareCreate, emptyCreate);
        assertEquals(bareCreate, guidanceOnlyCreate);

        String bareResume = provider().buildResumeCommand(new ResumeContext(Optional.of("019f9072-abc"),
                Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty())).command();
        String emptyResume = provider().buildResumeCommand(new ResumeContext(Optional.of("019f9072-abc"),
                Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty())
                .withLaunchResources(new LaunchResources(List.of(), Optional.empty()))).command();
        String guidanceOnlyResume = provider().buildResumeCommand(new ResumeContext(Optional.of("019f9072-abc"),
                Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty())
                .withLaunchResources(new LaunchResources(List.of(), Optional.of(Path.of("/guidance").toAbsolutePath()))))
                .command();
        assertEquals(bareResume, emptyResume);
        assertEquals(bareResume, guidanceOnlyResume);
    }

    /**
     * Codex declines remote outright; a remote launch that also requests
     * extra directories stays refused -- never launched without them.
     */
    @Test
    void remoteStaysRefusedEvenWithRequestedExtraDirectories() {
        LaunchPlan create = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.of(new SshRemote("host", "/remote/path")), Optional.empty(), Optional.empty(),
                false, false, Optional.empty(), List.of()).withLaunchResources(ONE_DIR));
        assertFalse(create.supported());

        LaunchPlan resume = provider().buildResumeCommand(new ResumeContext(Optional.of("019f9072-abc"),
                Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.of(new SshRemote("host", "/remote/path")),
                Optional.empty()).withLaunchResources(ONE_DIR));
        assertFalse(resume.supported());
    }

    /**
     * An eval codex session still runs the CLI as a local process (evalMode
     * only marks the session), so its requested directories are served on
     * both create and resume -- the exact commands of the non-eval paths.
     */
    @Test
    void evalSessionsServeRequestedDirectoriesAsLocalProcesses() {
        LaunchPlan created = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty(), Optional.empty(), true, false,
                Optional.of("Add a farewell method"), List.of()).withLaunchResources(ONE_DIR));
        assertTrue(created.supported());
        assertEquals(CODEX_ENV + "codex --sandbox danger-full-access --add-dir '" + Path.of("/wt/prereq").toAbsolutePath() + "'"
                + " -- 'Add a farewell method'", created.command());

        LaunchPlan resumed = provider().buildResumeCommand(new ResumeContext(Optional.of("019f9072-abc"),
                Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty(), true, false,
                List.of(), Optional.empty()).withLaunchResources(ONE_DIR));
        assertTrue(resumed.supported());
        assertEquals(CODEX_ENV + "codex --sandbox danger-full-access --add-dir '" + Path.of("/wt/prereq").toAbsolutePath() + "'"
                + " resume '019f9072-abc'", resumed.command());
    }

    // ---- local workflow access (typed read roots) --------------------------

    private static final LocalWorkflowAccess ACCESS = new LocalWorkflowAccess(
            List.of(Path.of("/stage/wf one").toAbsolutePath(), Path.of("/wt/prereq").toAbsolutePath()), Optional.of("ns-1"));

    private static CreateContext create() {
        return new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(), Optional.empty(), Optional.empty());
    }

    private static ResumeContext resume() {
        return new ResumeContext(Optional.of("019f9072-abc"), Optional.empty(), Path.of("/repo").toAbsolutePath(),
                Optional.empty(), Optional.empty());
    }

    @Test
    void createAndResumeRenderWorkflowReadRootsAfterTaskDirsWithoutRepeats() {
        String createBase = CODEX_ENV + "codex --sandbox danger-full-access";
        assertEquals(createBase + " --add-dir '" + Path.of("/wt/prereq").toAbsolutePath() + "' --add-dir '" + Path.of("/stage/wf one").toAbsolutePath() + "'",
                provider().buildCreateCommand(create().withLaunchResources(ONE_DIR)
                        .withWorkflowAccess(ACCESS)).command());
        assertEquals(createBase + " --add-dir '" + Path.of("/stage/wf one").toAbsolutePath() + "' --add-dir '" + Path.of("/wt/prereq").toAbsolutePath() + "'",
                provider().buildCreateCommand(create().withWorkflowAccess(ACCESS)).command());
        assertEquals(createBase + " --add-dir '" + Path.of("/stage/wf one").toAbsolutePath() + "' --add-dir '" + Path.of("/wt/prereq").toAbsolutePath() + "' resume '019f9072-abc'",
                provider().buildResumeCommand(resume().withWorkflowAccess(ACCESS)).command());
    }

    @Test
    void absentOrNamespaceOnlyAccessAndTaskResourcesStayUnchanged() {
        String bare = provider().buildCreateCommand(create()).command();
        assertEquals(bare, provider().buildCreateCommand(create().withWorkflowAccess(
                new LocalWorkflowAccess(List.of(), Optional.of("ns-1")))).command());
        assertEquals(provider().buildResumeCommand(resume()).command(), provider().buildResumeCommand(
                resume().withWorkflowAccess(new LocalWorkflowAccess(List.of(), Optional.of("ns-1")))).command());
        assertEquals(CODEX_ENV + "codex --sandbox danger-full-access" + NASTY_ADD_DIRS,
                provider().buildCreateCommand(create().withLaunchResources(NASTY_DIRS)).command());
    }

    @Test
    void remoteStaysRefusedWithWorkflowAccess() {
        assertFalse(provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo").toAbsolutePath(),
                Optional.of(new SshRemote("host", "/r")), Optional.empty()).withWorkflowAccess(ACCESS)).supported());
        assertFalse(provider().buildResumeCommand(new ResumeContext(Optional.of("019f9072-abc"),
                Optional.empty(), Path.of("/repo").toAbsolutePath(), Optional.of(new SshRemote("host", "/r")), Optional.empty())
                .withWorkflowAccess(ACCESS)).supported());
    }
}
