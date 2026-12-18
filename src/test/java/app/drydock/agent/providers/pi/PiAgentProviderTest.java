package app.drydock.agent.providers.pi;

import app.drydock.agent.api.AgentContext;
import app.drydock.agent.api.AgentKind;
import app.drydock.agent.api.CreateContext;
import app.drydock.agent.api.LaunchPlan;
import app.drydock.agent.api.McpAccess;
import app.drydock.agent.api.McpDelivery;
import app.drydock.agent.api.ResumeContext;
import app.drydock.agent.api.SessionIdStrategy;
import app.drydock.agent.api.StdioMcpServer;
import app.drydock.agent.spi.AgentProvider.EditorAskRequest;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.agent.providers.HostBinaryLocator;
import app.drydock.agent.providers.pi.internal.PiActivityExtensionSource;
import app.drydock.agent.providers.pi.internal.PiCapabilities;
import app.drydock.agent.providers.pi.internal.PiExecutableLocator;
import app.drydock.agent.providers.pi.internal.PiInitialPromptExtensionSource;
import app.drydock.agent.providers.pi.internal.PiMcpExtensionSource;
import app.drydock.domain.SshRemote;
import app.drydock.process.OwnerOnlyFiles;
import app.drydock.state.json.JsonParser;
import app.drydock.state.json.JsonValue;
import app.drydock.testing.Hosts;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PiAgentProviderTest {

    private PiAgentProvider provider() {
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(Path.of("/nonexistent/pi")),
                () -> PiCapabilities.of("1.3.0"));
        p.init(new AgentContext(Path.of("/tmp"), Path.of("/tmp/activity"), ForkJoinPool.commonPool()));
        return p;
    }

    @Test
    void identity() {
        PiAgentProvider p = provider();
        assertEquals(AgentKind.PI, p.kind());
        assertEquals("Pi", p.displayName());
        assertEquals(SessionIdStrategy.DISCOVERED, p.idStrategy());
    }

    @Test
    void createCarriesNoId() {
        LaunchPlan plan = provider().buildCreateCommand(
                new CreateContext("Session 1", "ignored-uuid", Path.of("/repo"), Optional.empty(), Optional.empty()));
        assertTrue(plan.supported());
        assertFalse(plan.sessionIdUsed());
        assertTrue(withoutActivity(plan.command()).endsWith("pi"));   // env-scrub prefix (if any) + "pi"; no id
    }

    @Test
    void createCarriesThePickedStartingModel() {
        LaunchPlan plan = provider().buildCreateCommand(new CreateContext("Session 1", "ignored-uuid",
                Path.of("/repo"), Optional.empty(), Optional.empty(),
                Optional.of("ai-gw-bedrock/bedrock/openai.gpt-5.4"), false, false, Optional.empty(), List.of()));
        assertTrue(plan.command().endsWith(" --model 'ai-gw-bedrock/bedrock/openai.gpt-5.4'"), plan.command());
    }

    @Test
    void createWithoutAModelOmitsTheModelFlag() {
        LaunchPlan plan = provider().buildCreateCommand(new CreateContext("Session 1", "ignored-uuid",
                Path.of("/repo"), Optional.empty(), Optional.empty(), Optional.empty(), false, false,
                Optional.empty(), List.of()));
        assertFalse(plan.command().contains("--model"), plan.command());
    }

    @Test
    void modelSuggestionsFallBackToTheCliProbeWithoutModelsJson() {
        // /nonexistent/pi: the probe cannot run, so without a models.json the
        // catalog is empty -- the picker still works on free text and
        // remembered models. Both settings sources are pinned away: the
        // machine's own ~/.pi/agent must never leak into a test.
        System.setProperty("drydock.pi.modelsJson", "/nonexistent/models.json");
        System.setProperty("drydock.pi.settingsJson", "/nonexistent/settings.json");
        try {
            assertTrue(provider().modelSuggestions().isEmpty());
        } finally {
            System.clearProperty("drydock.pi.modelsJson");
            System.clearProperty("drydock.pi.settingsJson");
        }
    }

    /** The models.json read needs no pi executable and spawns no subprocess. */
    @Test
    void modelSuggestionsReadModelsJsonWithoutASubprocess(@TempDir Path dir) throws Exception {
        Path modelsJson = Files.writeString(dir.resolve("models.json"), """
                {"providers": {"ai-gw-bedrock": {"models": [
                    {"id": "bedrock-openai/openai.gpt-5.4"},
                    {"id": "gpt-5-mini"}
                ]}}}
                """);
        System.setProperty("drydock.pi.modelsJson", modelsJson.toString());
        System.setProperty("drydock.pi.settingsJson", "/nonexistent/settings.json");
        try {
            assertEquals(List.of("bedrock-openai/openai.gpt-5.4", "gpt-5-mini"),
                    provider().modelSuggestions());
        } finally {
            System.clearProperty("drydock.pi.modelsJson");
            System.clearProperty("drydock.pi.settingsJson");
        }
    }

    /** The cost-router package's extension-registered models lead the list. */
    @Test
    void modelSuggestionsLeadWithTheCostRouterModels(@TempDir Path dir) throws Exception {
        Path modelsJson = Files.writeString(dir.resolve("models.json"), """
                {"providers": {"datadog-ai-gateway": {"models": [{"id": "glm-5-3-flash"}]}}}
                """);
        Path settingsJson = Files.writeString(dir.resolve("settings.json"), """
                {"packages": ["../../dd/datadog-pi-packages/packages/cost-router"]}
                """);
        System.setProperty("drydock.pi.modelsJson", modelsJson.toString());
        System.setProperty("drydock.pi.settingsJson", settingsJson.toString());
        try {
            assertEquals(List.of("cost-router/auto", "cost-router/auto-high", "glm-5-3-flash"),
                    provider().modelSuggestions());
            assertEquals(Optional.of("cost-router/auto"), provider().defaultModelSuggestion());
        } finally {
            System.clearProperty("drydock.pi.modelsJson");
            System.clearProperty("drydock.pi.settingsJson");
        }
    }

    /** Without the package, no router models and no default -- exactly the old catalog. */
    @Test
    void noCostRouterPackageMeansNoRouterModelsOrDefault(@TempDir Path dir) throws Exception {
        Path modelsJson = Files.writeString(dir.resolve("models.json"), """
                {"providers": {"datadog-ai-gateway": {"models": [{"id": "glm-5-3-flash"}]}}}
                """);
        Path settingsJson = Files.writeString(dir.resolve("settings.json"),
                "{\"packages\": [\"npm:@earendil-works/other-package\"]}");
        System.setProperty("drydock.pi.modelsJson", modelsJson.toString());
        System.setProperty("drydock.pi.settingsJson", settingsJson.toString());
        try {
            assertEquals(List.of("glm-5-3-flash"), provider().modelSuggestions());
            assertEquals(Optional.empty(), provider().defaultModelSuggestion());
        } finally {
            System.clearProperty("drydock.pi.modelsJson");
            System.clearProperty("drydock.pi.settingsJson");
        }
    }

    @Test
    void evalCreateSetsEvalEnvFlag() {
        LaunchPlan plan = provider().buildCreateCommand(
                new CreateContext("Session 1", "ignored-uuid", Path.of("/repo"),
                        Optional.empty(), Optional.empty(), true));
        String command = plan.command();
        assertTrue(command.contains("DRYDOCK_EVAL=1 "), command);
        assertTrue(withoutActivity(command).endsWith("pi -e '" + Path.of("/tmp/pi/drydock-eval.ts") + "'"), command);
    }

    @Test
    void nonEvalCreateOmitsEvalEnvFlag() {
        LaunchPlan plan = provider().buildCreateCommand(
                new CreateContext("Session 1", "ignored-uuid", Path.of("/repo"),
                        Optional.empty(), Optional.empty(), false));
        assertFalse(plan.command().contains("DRYDOCK_EVAL"));
    }

    @Test
    void resumeByIdWhenKnown() {
        LaunchPlan plan = provider().buildResumeCommand(
                new ResumeContext(Optional.of("019f9072-abc"), Optional.empty(), Path.of("/repo"), Optional.empty(), Optional.empty()));
        assertTrue(withoutActivity(plan.command()).endsWith("pi --session '019f9072-abc'"));
    }

    @Test
    void resumeUsesPickerWhenIdUnknown() {
        LaunchPlan plan = provider().buildResumeCommand(
                new ResumeContext(Optional.empty(), Optional.empty(), Path.of("/repo"), Optional.empty(), Optional.empty()));
        assertTrue(withoutActivity(plan.command()).endsWith("pi --resume"));   // picker; never --continue/--last
    }

    @Test
    void transferSummaryUsesPrintJsonOnTheExactConversation(@TempDir Path dir) throws Exception {
        Path executable = Files.writeString(dir.resolve("pi"), "#!/bin/sh\n");
        assertTrue(executable.toFile().setExecutable(true));
        HostBinaryLocator noNode = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.empty(); }
        };
        PiAgentProvider provider = new PiAgentProvider(new PiExecutableLocator(executable), noNode,
                () -> PiCapabilities.of("1.3.0"));
        provider.init(new AgentContext(dir, dir.resolve("activity"), ForkJoinPool.commonPool()));

        assertEquals(List.of("/usr/bin/env", "-u", "PI_CODING_AGENT", executable.toString(),
                        "--session", "conversation-42", "--print", "--mode", "json", "--no-tools", "--",
                        "summarize"),
                provider.buildTransferSummaryCommand(dir, "conversation-42", "summarize").orElseThrow());
    }

    @Test
    void headlessWriteRunPrintsOnTheExactConversationWithItsTools(@TempDir Path dir) throws Exception {
        Path executable = Files.writeString(dir.resolve("pi"), "#!/bin/sh\n");
        assertTrue(executable.toFile().setExecutable(true));
        HostBinaryLocator noNode = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.empty(); }
        };
        PiAgentProvider provider = new PiAgentProvider(new PiExecutableLocator(executable), noNode,
                () -> PiCapabilities.of("1.3.0"));

        List<String> command = provider.buildHeadlessWriteCommand(dir, dir.resolve("babysit"), "conversation-42",
                "read the delta").orElseThrow();

        assertTrue(command.get(3).matches("PI_SESSION_ID=[0-9a-f-]{36}"), command.toString());
        assertEquals(List.of("/usr/bin/env", "-u", "PI_CODING_AGENT", "<id>", executable.toString(),
                        "--session", "conversation-42", "--print", "--", "read the delta"),
                withIdMasked(command));
    }

    /**
     * Parity with the interactive path: the headless run carries the same
     * per-launch PI_SESSION_ID assignment that create and resume do (Pi reads
     * it from its launch env when it loads models.json), fresh per run.
     */
    @Test
    void headlessWriteRunCarriesThePerLaunchSessionIdAsInteractiveLaunchesDo(@TempDir Path dir) throws Exception {
        Path executable = Files.writeString(dir.resolve("pi"), "#!/bin/sh\n");
        assertTrue(executable.toFile().setExecutable(true));
        HostBinaryLocator noNode = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.empty(); }
        };
        PiAgentProvider provider = new PiAgentProvider(new PiExecutableLocator(executable), noNode,
                () -> PiCapabilities.of("1.3.0"));
        provider.init(new AgentContext(dir, dir.resolve("activity"), ForkJoinPool.commonPool()));

        String interactive = provider.buildResumeCommand(new ResumeContext(Optional.of("conversation-42"),
                Optional.empty(), dir, Optional.empty(), Optional.empty())).command();
        List<String> first = provider.buildHeadlessWriteCommand(dir, dir, "conversation-42", "go").orElseThrow();
        List<String> second = provider.buildHeadlessWriteCommand(dir, dir, "conversation-42", "go").orElseThrow();

        assertTrue(interactive.contains(PiAgentProvider.PI_SESSION_ID_VAR + "="), interactive);
        assertEquals(1, first.stream().filter(arg -> arg.startsWith(PiAgentProvider.PI_SESSION_ID_VAR + "=")).count(),
                first.toString());
        assertTrue(first.indexOf(first.get(3)) < first.indexOf(executable.toString()),
                "an env assignment, before the command: " + first);
        assertFalse(first.get(3).equals(second.get(3)), "a fresh id per run, as per interactive launch");
    }

    private static List<String> withIdMasked(List<String> command) {
        return command.stream().map(arg -> arg.startsWith("PI_SESSION_ID=") ? "<id>" : arg).toList();
    }

    @Test
    void transferSummaryPutsResolvedNodeOnPathForAShellLauncher(@TempDir Path dir) throws Exception {
        Path nodeDirectory = Files.createDirectory(dir.resolve("node-bin"));
        Path fakeNode = Files.createFile(nodeDirectory.resolve("node"));
        Path executable = Files.writeString(dir.resolve("pi"), "#!/bin/sh\n");
        assertTrue(executable.toFile().setExecutable(true));
        HostBinaryLocator nodeLocator = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.of(fakeNode); }
        };
        PiAgentProvider provider = new PiAgentProvider(new PiExecutableLocator(executable), nodeLocator,
                () -> PiCapabilities.of("1.3.0"));
        provider.init(new AgentContext(dir, dir.resolve("activity"), ForkJoinPool.commonPool()));

        List<String> command = provider.buildTransferSummaryCommand(
                dir, "conversation-42", "summarize").orElseThrow();

        assertTrue(command.get(3).startsWith("PATH=" + nodeDirectory + File.pathSeparator), command.toString());
        assertEquals(executable.toString(), command.get(4));
    }

    /**
     * Pi has no read-only mode, so a read-only session's command is
     * byte-for-byte the writing one and the provider reports the restriction
     * as unenforced. Inventing one out of {@code --exclude-tools} would rot
     * the moment pi adds an edit tool, and the chip would be a promise the
     * agent is not keeping.
     */
    @Test
    void readOnlyIsNotEnforcedAndChangesNothingOnTheCommandLine() {
        PiAgentProvider p = provider();
        String writing = p.buildCreateCommand(new CreateContext(
                "s", "x", Path.of("/repo"), Optional.empty(), Optional.empty(), false, false)).command();
        String reading = p.buildCreateCommand(new CreateContext(
                "s", "x", Path.of("/repo"), Optional.empty(), Optional.empty(), false, true)).command();

        // Pi mints a fresh PI_SESSION_ID per invocation, so the ids differ by
        // design; everything else must be identical.
        assertEquals(withoutSessionId(writing), withoutSessionId(reading));
        assertFalse(p.enforcesReadOnly());
    }

    private static String withoutSessionId(String command) {
        return command.replaceAll("PI_SESSION_ID='[^']*'", "PI_SESSION_ID='<id>'");
    }

    /**
     * Strips what the activity extension adds to every launch (the env var
     * and the {@code -e} flag), so tests of the other flags stay about those
     * flags; {@link #anActivityExtensionRidesEveryLaunch} asserts them.
     */
    private static String withoutActivity(String command) {
        return command.replaceAll("DRYDOCK_ACTIVITY_DIR='[^']*' ", "")
                .replaceAll(" -e '[^']*drydock-activity\\.ts'", "");
    }

    @Test
    void remoteIsUnsupported() {
        LaunchPlan createPlan = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.of(new SshRemote("host", "/remote/path")), Optional.empty()));
        assertFalse(createPlan.supported());

        LaunchPlan resumePlan = provider().buildResumeCommand(
                new ResumeContext(Optional.of("id"), Optional.empty(), Path.of("/repo"),
                        Optional.of(new SshRemote("host", "/remote/path")), Optional.empty()));
        assertFalse(resumePlan.supported());

        assertFalse(provider().supportsRemote());
    }

    @Test
    void remoteDeclinedButActivityConversationsAndDiscoveryPresent() {
        PiAgentProvider p = provider();
        assertTrue(p.activity().isPresent());
        assertTrue(p.conversations().isPresent());
        assertTrue(p.idDiscovery().isPresent());
    }

    /** A supported provider whose native-MCP adapter can be installed. */
    private PiAgentProvider bridgeProvider(Path state) {
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(Path.of("/nonexistent/pi")),
                () -> PiCapabilities.of("1.3.0"));
        p.init(new AgentContext(state, state.resolve("activity"), ForkJoinPool.commonPool()));
        return p;
    }

    private static McpAccess access(Path configFile) {
        return new McpAccess("http://127.0.0.1:1234/mcp", "tok-abc", Optional.of(configFile));
    }

    @Test
    void editorAskReceiptDirectoryIsCreatedOnlyForAnAcceptedLaunch(@TempDir Path state) throws Exception {
        PiAgentProvider p = bridgeProvider(state);
        Path config = state.resolve("mcp.json");
        Files.writeString(config, "{}");
        CreateContext valid = new CreateContext("Q&A", "pi-session", state, Optional.empty(),
                Optional.of(access(config)), Optional.empty(), false, true, Optional.empty(), List.of(),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        String marker = EditorAskRecord.newId();
        var accepted = p.prepareEditorAskCreate(valid,
                new EditorAskRequest("launch-0001", marker, "Answer " + marker));
        Path receipts = state.resolve("pi/editor-ask/launch-0001");
        assertTrue(accepted.accepted(), accepted.refusal());
        assertTrue(Files.isDirectory(receipts));
        if (OwnerOnlyFiles.posix(receipts)) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(receipts));
        }
        assertTrue(accepted.plan().command().contains(receipts.toString()));
        accepted.observer().orElseThrow().close();
        assertFalse(Files.exists(receipts));
        assertTrue(Files.isDirectory(receipts.getParent()), "the shared receipt parent must remain");

        String refusedMarker = EditorAskRecord.newId();
        var refused = p.prepareEditorAskCreate(new CreateContext("Q&A", "pi-session", state,
                        Optional.empty(), Optional.empty()),
                new EditorAskRequest("launch-0002", refusedMarker, "No tools " + refusedMarker));
        assertFalse(refused.accepted());
        assertFalse(Files.exists(state.resolve("pi/editor-ask/launch-0002")),
                "a context refusal must not create a receipt directory");
    }

    @Test
    void deliveryIsConfigFile() {
        assertEquals(McpDelivery.CONFIG_FILE, provider().mcpDelivery());
    }

    /**
     * When the pi file is a Node script and {@code node} resolves, the
     * launch invokes {@code node <pi-script>} directly, bypassing the
     * script's {@code #!/usr/bin/env node} shebang so a bare inherited PATH
     * (a Finder/Dock launch whose login-shell merge never landed) cannot
     * make {@code env node} fail with "env: node: No such file or
     * directory". An empty file stands in for "no readable shebang" -- the
     * historical assumption the prefix predates.
     */
    @Test
    void nodePrefixBypassesTheShebangWhenBothResolve(@TempDir Path dir) throws Exception {
        Path fakeNode = Files.createFile(dir.resolve("node"));
        Path fakePi = Files.createFile(dir.resolve("pi"));
        assertTrue(fakePi.toFile().setExecutable(true));
        HostBinaryLocator nodeLocator = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.of(fakeNode); }
        };
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(fakePi), nodeLocator,
                () -> PiCapabilities.of("1.3.0"));
        p.init(new AgentContext(Path.of("/tmp"), Path.of("/tmp/activity"), ForkJoinPool.commonPool()));
        String command = p.buildCreateCommand(
                new CreateContext("S", "x", Path.of("/repo"), Optional.empty(), Optional.empty())).command();
        int nodeIdx = command.indexOf("'" + fakeNode + "'");
        int piIdx = command.indexOf("'" + fakePi + "'");
        assertTrue(nodeIdx >= 0 && piIdx > nodeIdx,
                "node must precede the pi script (bypassing the shebang): " + command);
        assertTrue(withoutActivity(command).endsWith("'" + fakePi + "'"), command);
    }

    /**
     * A pi file shebanged for a shell -- the managed installer's
     * {@code #!/bin/sh} launcher at {@code ~/.local/bin/pi} -- must never be
     * handed to {@code node}: node parses the shell script as JavaScript and
     * dies on its first line (observed 2026-10-13 against pi 1.2.0 -- every
     * managed-install launch exited with {@code SyntaxError: Unexpected
     * token 'case'}). The launcher must run directly; it puts pi's bundled
     * node on PATH itself, so a bare inherited PATH costs nothing.
     */
    @Test
    void aShellShebangedLauncherIsRunDirectlyEvenWhenNodeResolves(@TempDir Path dir) throws Exception {
        Path fakeNode = Files.createFile(dir.resolve("node"));
        Path fakePi = Files.createFile(dir.resolve("pi"));
        Files.writeString(fakePi, "#!/bin/sh\ncase \"$0\" in\n esac\n");
        assertTrue(fakePi.toFile().setExecutable(true));
        HostBinaryLocator nodeLocator = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.of(fakeNode); }
        };
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(fakePi), nodeLocator,
                () -> PiCapabilities.of("1.3.0"));
        p.init(new AgentContext(Path.of("/tmp"), Path.of("/tmp/activity"), ForkJoinPool.commonPool()));
        String command = p.buildCreateCommand(
                new CreateContext("S", "x", Path.of("/repo"), Optional.empty(), Optional.empty())).command();
        assertFalse(command.contains("'" + fakeNode + "'"),
                "a shell launcher must not be fed to node: " + command);
        assertTrue(withoutActivity(command).endsWith("'" + fakePi + "'"), command);
    }

    /**
     * A shell launcher's PATH assignment must defer to the launching shell:
     * {@code ShellCommandAdapter} has already prefixed the dogbrew shims and
     * the user's rc files repaired the rest, and this being the last PATH
     * assignment before pi means a literal snapshot of the IDE's frozen
     * PATH would win over both and silently drop them (that is how a
     * drydock-held pi lost ddtool from PATH and could not resolve its
     * models.json {@code !ddtool} apiKey, while the same pi in a terminal
     * worked).
     */
    @Test
    void aShellLauncherDefersPathToTheLaunchingShell(@TempDir Path dir) throws Exception {
        Path nodeDirectory = Files.createDirectory(dir.resolve("node-bin"));
        Path fakeNode = Files.createFile(nodeDirectory.resolve("node"));
        Path fakePi = Files.writeString(dir.resolve("pi"), "#!/bin/sh\n");
        assertTrue(fakePi.toFile().setExecutable(true));
        HostBinaryLocator nodeLocator = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.of(fakeNode); }
        };
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(fakePi), nodeLocator,
                () -> PiCapabilities.of("1.3.0"));
        p.init(new AgentContext(dir, dir.resolve("activity"), ForkJoinPool.commonPool()));
        String command = p.buildCreateCommand(
                new CreateContext("S", "x", Path.of("/repo"), Optional.empty(), Optional.empty())).command();

        String expected = "PATH='" + nodeDirectory + ":'\"$PATH\" ";
        assertTrue(command.contains(expected),
                "the node directory must be prepended with a deferred $PATH tail: " + command);
        // No second, literal PATH assignment anywhere in the command.
        assertEquals(1, command.split("PATH=").length - 1,
                "exactly one PATH assignment, the deferred one: " + command);
    }

    /**
     * The real managed-install shape: the located pi path is a symlink to
     * the shell launcher. The shebang must be read through the link -- a
     * check on the link itself finds no file content and would wrongly keep
     * the {@code node} prefix.
     */
    @Test
    void aSymlinkToAShellLauncherIsRecognisedThroughTheLink(@TempDir Path dir) throws Exception {
        Path fakeNode = Files.createFile(dir.resolve("node"));
        Path launcher = Files.createFile(dir.resolve("real-pi"));
        Files.writeString(launcher, "#!/bin/sh\nexec real-pi-bin\n");
        assertTrue(launcher.toFile().setExecutable(true));
        Hosts.assumeSymlinks(dir);
        Path fakePi = Files.createSymbolicLink(dir.resolve("pi"), launcher);
        HostBinaryLocator nodeLocator = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.of(fakeNode); }
        };
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(fakePi), nodeLocator,
                () -> PiCapabilities.of("1.3.0"));
        p.init(new AgentContext(Path.of("/tmp"), Path.of("/tmp/activity"), ForkJoinPool.commonPool()));
        String command = p.buildCreateCommand(
                new CreateContext("S", "x", Path.of("/repo"), Optional.empty(), Optional.empty())).command();
        assertFalse(command.contains("'" + fakeNode + "'"),
                "the shell shebang must be seen through the symlink: " + command);
    }

    @Test
    void headlessProcessUsesNodeWithoutAShellAndSharesTheProviderEnvironment(@TempDir Path dir) throws Exception {
        Path nodeDir = Files.createDirectory(dir.resolve("node bin"));
        Path node = Files.createFile(nodeDir.resolve("node"));
        Path pi = dir.resolve("pi");
        Files.writeString(pi, "#!/usr/bin/env node\n");
        assertTrue(pi.toFile().setExecutable(true));
        HostBinaryLocator nodeLocator = new HostBinaryLocator("node", List.of()) {
            @Override public Optional<Path> locate() { return Optional.of(node); }
        };
        PiAgentProvider provider = new PiAgentProvider(new PiExecutableLocator(pi), nodeLocator, null);
        var script = provider.headlessProcess().orElseThrow();
        assertEquals(List.of(node.toString(), pi.toString()), script.argv());
        assertTrue(script.unsetEnvironment().contains("PI_CODING_AGENT"));
        UUID scriptId = UUID.fromString(script.environment().get("PI_SESSION_ID"));

        Files.writeString(pi, "#!/bin/sh\n");
        var wrapper = provider.headlessProcess().orElseThrow();
        assertEquals(List.of(pi.toString()), wrapper.argv());
        assertTrue(wrapper.environment().get("PATH").startsWith(nodeDir + File.pathSeparator));
        assertFalse(scriptId.equals(UUID.fromString(wrapper.environment().get("PI_SESSION_ID"))));
    }

    /** A genuine {@code #!/usr/bin/env node} script keeps the node prefix. */
    @Test
    void aNodeShebangedScriptKeepsTheNodePrefix(@TempDir Path dir) throws Exception {
        Path fakeNode = Files.createFile(dir.resolve("node"));
        Path fakePi = Files.createFile(dir.resolve("pi"));
        Files.writeString(fakePi, "#!/usr/bin/env node\nimport {} from \"node:module\";\n");
        assertTrue(fakePi.toFile().setExecutable(true));
        HostBinaryLocator nodeLocator = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.of(fakeNode); }
        };
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(fakePi), nodeLocator,
                () -> PiCapabilities.of("1.3.0"));
        p.init(new AgentContext(Path.of("/tmp"), Path.of("/tmp/activity"), ForkJoinPool.commonPool()));
        String command = p.buildCreateCommand(
                new CreateContext("S", "x", Path.of("/repo"), Optional.empty(), Optional.empty())).command();
        int nodeIdx = command.indexOf("'" + fakeNode + "'");
        int piIdx = command.indexOf("'" + fakePi + "'");
        assertTrue(nodeIdx >= 0 && piIdx > nodeIdx,
                "a node script keeps the shebang-bypassing prefix: " + command);
    }

    /**
     * When {@code node} cannot be resolved but {@code pi} can, the launch
     * falls back to the pi path alone -- relying on the shebang plus a
     * merged PATH -- rather than emitting a broken {@code node} reference.
     */
    @Test
    void piAloneWhenNodeUnresolved(@TempDir Path dir) throws Exception {
        Path fakePi = Files.createFile(dir.resolve("pi"));
        assertTrue(fakePi.toFile().setExecutable(true));
        HostBinaryLocator noNode = new HostBinaryLocator("node", List.of()) {
            @Override protected Optional<Path> discover() { return Optional.empty(); }
        };
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(fakePi), noNode,
                () -> PiCapabilities.of("1.3.0"));
        p.init(new AgentContext(Path.of("/tmp"), Path.of("/tmp/activity"), ForkJoinPool.commonPool()));
        String command = p.buildCreateCommand(
                new CreateContext("S", "x", Path.of("/repo"), Optional.empty(), Optional.empty())).command();
        assertTrue(withoutActivity(command).endsWith("'" + fakePi + "'"), command);
        assertFalse(command.contains(" node"), "no node prefix when unresolved: " + command);
    }

    @Test
    void nativeMcpFlagsCarryTheConfigPathAndTheAdapterButNeverTheToken(@TempDir Path state) {
        Path config = state.resolve("mcp").resolve("s1.json");
        LaunchPlan plan = bridgeProvider(state).buildCreateCommand(
                new CreateContext("Session 1", "ignored-uuid", Path.of("/repo"),
                        Optional.empty(), Optional.of(access(config))));

        String command = plan.command();
        assertTrue(command.startsWith("env -u PI_CODING_AGENT DRYDOCK_MCP_CONFIG='" + config + "' "),
                command);
        assertTrue(withoutActivity(command)
                .endsWith("pi -e '" + state.resolve("pi").resolve("drydock-mcp.ts") + "'"), command);
        assertFalse(command.contains("tok-abc"), "the token must never reach the command line");
    }

    @Test
    void nativeMcpFlagsSurviveAStateDirectoryContainingASpace(@TempDir Path parent) throws Exception {
        Path state = Files.createDirectories(parent.resolve("Application Support").resolve("Drydock"));
        Path config = state.resolve("mcp").resolve("s1.json");
        String command = bridgeProvider(state).buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo"), Optional.empty(), Optional.of(access(config))))
                .command();

        assertTrue(command.contains("DRYDOCK_MCP_CONFIG='" + config + "'"), command);
        assertTrue(command.contains("-e '" + state.resolve("pi").resolve("drydock-mcp.ts") + "'"), command);
    }

    @Test
    void resumeCarriesTheSameFlags(@TempDir Path state) {
        Path config = state.resolve("mcp").resolve("s1.json");
        String command = bridgeProvider(state).buildResumeCommand(
                new ResumeContext(Optional.of("019f9072-abc"), Optional.empty(), Path.of("/repo"),
                        Optional.empty(), Optional.of(access(config))))
                .command();

        assertTrue(command.contains("DRYDOCK_MCP_CONFIG='" + config + "'"), command);
        assertTrue(withoutActivity(command).endsWith("--session '019f9072-abc'"), command);
        assertTrue(command.contains(" -e '"), command);
        assertFalse(command.contains("tok-abc"), "the token must never reach the command line");
    }

    @Test
    void preOnePiCannotLaunch(@TempDir Path state) {
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(Path.of("/nonexistent/pi")),
                () -> PiCapabilities.of("0.79.10"));
        p.init(new AgentContext(state, state.resolve("activity"), ForkJoinPool.commonPool()));

        LaunchPlan plan = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(state.resolve("mcp").resolve("s1.json")))));

        assertFalse(plan.supported());
    }

    @Test
    void preOnePiIsUnavailableAndExplainsTheRequirement(@TempDir Path state) throws Exception {
        Path executable = Files.createFile(state.resolve("pi"));
        assertTrue(executable.toFile().setExecutable(true));
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(executable),
                () -> PiCapabilities.of("0.99.0"));
        p.init(new AgentContext(state, state.resolve("activity"), ForkJoinPool.commonPool()));

        assertTrue(p.locateExecutable().isEmpty());
        assertTrue(p.describeSearched().contains("Pi 1.x or newer is required"), p.describeSearched());
        assertTrue(p.describeSearched().contains("0.99.0"), p.describeSearched());
    }

    @Test
    void oneXPiIsAvailable(@TempDir Path state) throws Exception {
        Path executable = Files.createFile(state.resolve("pi"));
        assertTrue(executable.toFile().setExecutable(true));
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(executable),
                () -> PiCapabilities.of("1.0.0"));
        p.init(new AgentContext(state, state.resolve("activity"), ForkJoinPool.commonPool()));

        assertEquals(Optional.of(executable), p.locateExecutable());
    }

    @Test
    void anUnreadableStartupVersionDoesNotPermanentlyHidePi(@TempDir Path state) throws Exception {
        Path executable = Files.createFile(state.resolve("pi"));
        assertTrue(executable.toFile().setExecutable(true));
        AtomicInteger calls = new AtomicInteger();
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(executable),
                () -> PiCapabilities.of(calls.incrementAndGet() == 1 ? "unknown" : "1.3.0"));
        p.init(new AgentContext(state, state.resolve("activity"), ForkJoinPool.commonPool()));

        assertEquals(Optional.of(executable), p.locateExecutable(),
                "a transient startup probe must not be frozen into AgentRegistry's availability cache");
        assertTrue(p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.empty())).supported(),
                "command construction must retry the unparseable probe");
        assertEquals(2, calls.get());
    }

    @Test
    void noMcpAccessMeansNoFlagsEvenOnAModernPi(@TempDir Path state) {
        String command = bridgeProvider(state).buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo"), Optional.empty(), Optional.empty())).command();
        assertFalse(command.contains("DRYDOCK_MCP_CONFIG"), command);
        assertFalse(command.contains("DRYDOCK_STDIO_MCP_SERVERS"), command);
        assertTrue(withoutActivity(command).endsWith("pi"), command);
    }

    private static final StdioMcpServer IDE = new StdioMcpServer("jetbrains", "/jbr/bin/java",
            List.of("-cp", "/ide/lib/a.jar:/ide/lib/b.jar", "com.intellij.mcpserver.stdio.McpStdioRunnerKt"),
            Map.of("IJ_MCP_SERVER_PORT", "64342", "IJ_MCP_SERVER_PROJECT_PATH", "/wt/repo-task"));

    /** A provider on a pi with native MCP support, which the IDE server needs. */
    private PiAgentProvider mcpProvider(Path state, String version) {
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(Path.of("/nonexistent/pi")),
                () -> PiCapabilities.of(version));
        p.init(new AgentContext(state, state.resolve("activity"), ForkJoinPool.commonPool()));
        return p;
    }

    /** The servers JSON the IDE extension is handed, parsed back out of the shell-quoted assignment. */
    private static JsonValue.JsonObject inlineServers(String command) throws Exception {
        String marker = "DRYDOCK_STDIO_MCP_SERVERS='";
        int start = command.indexOf(marker);
        assertTrue(start >= 0, command);
        int from = start + marker.length();
        return (JsonValue.JsonObject) JsonParser.parse(command.substring(from, command.indexOf('\'', from)));
    }

    private static void assertIdeServer(JsonValue.JsonObject config) {
        JsonValue.JsonObject server = (JsonValue.JsonObject)
                ((JsonValue.JsonObject) config.get("mcpServers")).get("jetbrains");
        assertEquals("/jbr/bin/java", ((JsonValue.JsonString) server.get("command")).value());
        assertEquals(IDE.args(), ((JsonValue.JsonArray) server.get("args")).elements().stream()
                .map(element -> ((JsonValue.JsonString) element).value()).toList());
        JsonValue.JsonObject env = (JsonValue.JsonObject) server.get("env");
        assertEquals("64342", ((JsonValue.JsonString) env.get("IJ_MCP_SERVER_PORT")).value());
        assertEquals("/wt/repo-task", ((JsonValue.JsonString) env.get("IJ_MCP_SERVER_PROJECT_PATH")).value());
    }

    @Test
    void aCreatedSessionHandsTheIdeServerToTheIdeExtension(@TempDir Path state) throws Exception {
        String command = mcpProvider(state, "1.3.0").buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo"), Optional.empty(), Optional.empty())
                        .withStdioMcpServers(List.of(IDE))).command();

        assertIdeServer(inlineServers(command));
        Path extension = state.resolve("pi").resolve("drydock-mcp.ts");
        assertTrue(withoutActivity(command).endsWith("pi -e '" + extension + "'"), command);
        assertEquals(PiMcpExtensionSource.SOURCE, Files.readString(extension));
        assertFalse(command.contains("DRYDOCK_MCP_CONFIG"), "no Drydock server was offered: " + command);
    }

    @Test
    void aResumedSessionHandsTheIdeServerOverToo(@TempDir Path state) throws Exception {
        String command = mcpProvider(state, "1.3.0").buildResumeCommand(
                new ResumeContext(Optional.of("019f9072-abc"), Optional.empty(), Path.of("/repo"),
                        Optional.empty(), Optional.empty()).withStdioMcpServers(List.of(IDE))).command();

        assertIdeServer(inlineServers(command));
        assertTrue(withoutActivity(command).endsWith("-e '" + state.resolve("pi").resolve("drydock-mcp.ts")
                + "' --session '019f9072-abc'"), command);
    }

    @Test
    void theDrydockAndIdeServersShareOneNativeMcpAdapter(@TempDir Path state) throws Exception {
        Path config = state.resolve("mcp").resolve("s1.json");
        String command = mcpProvider(state, "1.3.0").buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo"), Optional.empty(), Optional.of(access(config)))
                        .withStdioMcpServers(List.of(IDE))).command();

        assertTrue(command.startsWith("env -u PI_CODING_AGENT DRYDOCK_MCP_CONFIG='" + config + "' "), command);
        assertIdeServer(inlineServers(command));
        assertTrue(withoutActivity(command)
                .endsWith("pi -e '" + state.resolve("pi").resolve("drydock-mcp.ts") + "'"), command);
    }

    @Test
    void aPreOnePiCannotLaunchWithAnIdeServer(@TempDir Path state) {
        LaunchPlan plan = mcpProvider(state, "0.99.0").buildCreateCommand(
                new CreateContext("s", "x", Path.of("/repo"), Optional.empty(), Optional.empty())
                        .withStdioMcpServers(List.of(IDE)));

        assertFalse(plan.supported());
    }

    /**
     * The property the memoised future exists for: a failed write must not be
     * latched, or one transient IOException costs every Pi tab its tools for
     * the rest of the process run. This exercises the shared {@code memoised}
     * helper via the extension-install slot; {@link
     * #aFailedProbeIsNotLatchedAndTheNextLaunchRetries} exercises the same
     * un-publish path via the capabilities slot.
     */
    @Test
    void aFailedWriteIsNotLatchedAndTheNextLaunchRetries(@TempDir Path parent) throws Exception {
        assumeTrue(OwnerOnlyFiles.posix(parent), "a read-only directory is made with POSIX permissions");
        Path state = Files.createDirectories(parent.resolve("state"));
        Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("r-xr-xr-x"));
        PiAgentProvider p = bridgeProvider(state);
        Path config = state.resolve("mcp").resolve("s1.json");

        try {
            String firstAttempt = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                    Optional.empty(), Optional.of(access(config)))).command();
            assertTrue(firstAttempt.endsWith("pi"), "a failed install must degrade, not fail the launch");
        } finally {
            // Restore in a finally, or a failed assertion also fails @TempDir
            // cleanup and buries the real error.
            Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwxr-xr-x"));
        }

        String secondAttempt = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config)))).command();
        assertTrue(secondAttempt.contains(" -e '"), "the next launch must retry: " + secondAttempt);
    }

    /**
     * The capabilities-slot counterpart to {@link
     * #aFailedWriteIsNotLatchedAndTheNextLaunchRetries}: a probe reporting
     * {@code "unknown"} on its first call must not be latched, or one
     * transient probe failure costs every Pi tab its tools for the rest of
     * the process run. Also the only test that drives an injected probe through
     * {@code memoised} instead of around it, so it is the one place the
     * "start both, join both" path and the un-publish branch are both
     * actually exercised for the capabilities slot.
     */
    @Test
    void aFailedProbeIsNotLatchedAndTheNextLaunchRetries(@TempDir Path state) {
        AtomicInteger calls = new AtomicInteger();
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(Path.of("/nonexistent/pi")),
                () -> PiCapabilities.of(calls.incrementAndGet() == 1 ? "unknown" : "1.3.0"));
        p.init(new AgentContext(state, state.resolve("activity"), ForkJoinPool.commonPool()));
        Path config = state.resolve("mcp").resolve("s1.json");

        LaunchPlan firstAttempt = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config))));
        assertTrue(firstAttempt.supported(),
                "an unknown probe must not turn a selectable local Pi into unsupported context");

        String secondAttempt = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config)))).command();
        assertTrue(secondAttempt.contains(" -e '"),
                "a probe that recovers must be retried, not latched to \"unknown\": " + secondAttempt);
    }

    /**
     * A version that parses but sits below the 1.0.0 floor is worth
     * memoising -- re-probing cannot change it. Unlike {@link
     * #aFailedProbeIsNotLatchedAndTheNextLaunchRetries}, the second call must
     * see the SAME degraded result even though the injected probe would
     * happily report a modern version on a later call.
     */
    @Test
    void aParsedSubFloorVersionIsMemoisedAndNotReprobed(@TempDir Path state) {
        AtomicInteger calls = new AtomicInteger();
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(Path.of("/nonexistent/pi")),
                () -> PiCapabilities.of(calls.incrementAndGet() == 1 ? "0.99.0" : "1.3.0"));
        p.init(new AgentContext(state, state.resolve("activity"), ForkJoinPool.commonPool()));
        Path config = state.resolve("mcp").resolve("s1.json");

        LaunchPlan firstAttempt = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config))));
        assertFalse(firstAttempt.supported(),
                "a parsed version below the supported floor must remain unsupported");

        LaunchPlan secondAttempt = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config))));
        assertFalse(secondAttempt.supported());
        assertEquals(1, calls.get(), "the probe must run exactly once");
    }

    /**
     * F2: a version that does NOT parse -- here a stray "v" prefix surviving
     * {@code PiVersionProbe}'s whitespace-token parse -- must not be latched
     * any more than the probe's own {@code "unknown"} is. Complements {@link
     * #aFailedProbeIsNotLatchedAndTheNextLaunchRetries}, which covers the
     * literal {@code "unknown"} case.
     */
    @Test
    void anUnparseableVersionIsNotLatchedAndTheNextLaunchRetries(@TempDir Path state) {
        AtomicInteger calls = new AtomicInteger();
        PiAgentProvider p = new PiAgentProvider(new PiExecutableLocator(Path.of("/nonexistent/pi")),
                () -> PiCapabilities.of(calls.incrementAndGet() == 1 ? "v1.3.0" : "1.3.0"));
        p.init(new AgentContext(state, state.resolve("activity"), ForkJoinPool.commonPool()));
        Path config = state.resolve("mcp").resolve("s1.json");

        LaunchPlan firstAttempt = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config))));
        assertTrue(firstAttempt.supported(),
                "an unparseable probe must not turn a selectable local Pi into unsupported context");

        String secondAttempt = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config)))).command();
        assertTrue(secondAttempt.contains(" -e '"),
                "an unparseable read must be retried, not latched: " + secondAttempt);
    }

    /**
     * Two tabs opened together must both receive the path rather than one
     * racing the other into a degraded launch. This does NOT prove
     * {@code memoised} de-duplicated the install to a single write --
     * {@code PiExtensionInstaller} is safe under concurrency by construction
     * (atomic, per-call temp names), so duplicate writes are harmless and not
     * worth a test-only counting seam. What this checks is only that no
     * concurrent caller degrades.
     */
    @Test
    void concurrentLaunchesAllReceiveTheExtensionPath(@TempDir Path state) throws Exception {
        PiAgentProvider p = bridgeProvider(state);
        Path config = state.resolve("mcp").resolve("s1.json");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<String>> calls = java.util.Collections.nCopies(4,
                    () -> p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                            Optional.empty(), Optional.of(access(config)))).command());
            for (Future<String> f : pool.invokeAll(calls)) {
                assertTrue(f.get().contains(" -e '"), f.get());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The guard that keeps a vanished extension file from stopping a Pi tab
     * starting at all.
     *
     * <p>{@code pi -e <missing>} exits 1 -- the tab never opens -- so a memo
     * that outlived its file would take down every later launch in the app
     * run. That is the one failure the whole bridge is built to avoid, and
     * until this test it rested on code-level reasoning alone.</p>
     *
     * <p>Two properties, and the second is the one an implementation can pass
     * the first half of while still being wrong: the affected launch degrades
     * rather than emitting {@code -e} at a path that is not there, AND the memo
     * un-latches, so the launch after it reinstalls instead of repeating the
     * same false success forever.</p>
     */
    @Test
    void aVanishedExtensionDegradesThenReinstallsOnTheNextLaunch(@TempDir Path state) throws Exception {
        PiAgentProvider p = bridgeProvider(state);
        Path config = state.resolve("mcp").resolve("s1.json");
        Path installed = state.resolve("pi").resolve("drydock-mcp.ts");

        String first = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config)))).command();
        assertTrue(first.contains(" -e '") && first.contains("drydock-mcp.ts"),
                "the first launch should ship the bridge: " + first);
        assertTrue(Files.exists(installed), "the installer should have written " + installed);

        Files.delete(installed);

        String afterDeletion = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config)))).command();
        // Per-slot degrade: only the vanished extension's flag is withheld; the
        // activity extension is independent and still rides this launch.
        assertFalse(afterDeletion.contains(" -e '" + installed + "'"),
                "a vanished extension must degrade, never point -e at a missing path: " + afterDeletion);
        assertTrue(afterDeletion.contains("drydock-activity.ts"), afterDeletion);

        String next = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.of(access(config)))).command();
        assertTrue(next.contains(" -e '" + installed + "'"),
                "the memo must un-latch so the next launch reinstalls: " + next);
        assertTrue(Files.exists(installed), "the extension should be back on disk");
    }

    /** The task is handed to the one-shot extension, not Pi's startup parser. */
    @Test
    void theInitialPromptIsSubmittedByTheStartupExtension() {
        String command = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.empty(), false, false, Optional.of("Add a farewell method"))).command();
        assertEquals("Add a farewell method", decodedInitialPrompt(command));
        assertTrue(withoutActivity(command).endsWith(" -e '" + Path.of("/tmp/pi/drydock-initial-prompt.ts") + "'"), command);
        assertFalse(command.contains(" -- 'Add a farewell method'"), command);
    }

    @Test
    void anImplementationPromptSurvivesBase64EnvironmentTransport() {
        String prompt = "Implement issue #42.\n\nReview the issue's gates and add `Closes #42`.";

        String command = provider().buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.empty(), false, false, Optional.of(prompt))).command();

        assertEquals(prompt, decodedInitialPrompt(command));
    }

    @Test
    void theInitialPromptExtensionSubmitsOnceAfterSessionStartup() {
        String source = PiInitialPromptExtensionSource.SOURCE;
        assertTrue(source.contains("delete process.env[PROMPT_ENV]"), source);
        assertTrue(source.contains("pi.on(\"session_start\""), source);
        assertTrue(source.contains("if (submitted) return"), source);
        assertTrue(source.contains("pi.sendUserMessage(task, { expandPromptTemplates: task.startsWith(\"/\") && task.indexOf(\"\\n\") < 0 })"),
                source);
        assertTrue(source.contains("framingPending = true"), source);
        // The submission settles on the startup model before it runs: a
        // one-tick deferral raced another extension's async session_start
        // handler restoring the model (cost-router/auto), and the run
        // started mid-restore.
        assertTrue(source.contains("const MODEL_SETTLE_MS"), source);
        assertTrue(source.contains("pi.on(\"model_select\""), source);
        assertTrue(source.contains("clearTimeout(settleTimer)"), source);
        assertTrue(source.contains("if (!sessionStarted || submitted) return"), source);
    }

    /**
     * The framing/task split is a wire contract between the composer ({@code
     * NewTaskPlan}) and this extension: the generated TypeScript must carry
     * the exact separator byte sequence, and must deliver the framing as a
     * non-displaying custom message on the run the extension itself
     * submits.
     *
     * <p>This test is the drift tripwire: it pins substrings of the
     * generated source, not behavior. The behavioral counterpart
     * ({@code theGeneratedInitialPromptExtension*} scenarios below) executes
     * the generated extension on a JVM-embedded JS engine with a mock pi.</p>
     */
    @Test
    void theInitialPromptExtensionSplitsFramingFromTaskOnTheSeparatorContract() {
        String source = PiInitialPromptExtensionSource.SOURCE;
        assertTrue(source.contains("const TASK_SEPARATOR = \"" + CreateContext.TASK_SEPARATOR + "\";"), source);
        assertTrue(source.contains("pi.on(\"before_agent_start\""), source);
        assertTrue(source.contains("event.messageType !== \"user\""), source);
        assertTrue(source.contains("customType: \"drydock.task-framing\""), source);
        assertTrue(source.contains("display: false"), source);
        assertTrue(source.contains("if (!framingPending || !framing) return"), source);
        // The clearing pin must sit in HANDLER context: a bare
        // contains("framingPending = false") is vacuously satisfied by the
        // `let framingPending = false;` declaration alone.
        int messageTypeGuard = source.indexOf("event.messageType !== \"user\"");
        assertTrue(messageTypeGuard >= 0, source);
        assertTrue(source.indexOf("framingPending = false", messageTypeGuard) >= 0, source);
        // Empty-task drop is visible.
        assertTrue(source.contains("initial prompt had framing but no task"), source);
        // The settle deferral stays: the submission is scheduled through a
        // timer, re-armed on every model_select.
        assertTrue(source.contains("setTimeout(submitTask, MODEL_SETTLE_MS)"), source);
        // Expansion is on only for a single-line task starting with '/'.
        assertTrue(source.contains("task.startsWith(\"/\") && task.indexOf(\"\\n\") < 0"), source);
    }

    // ------------------------------------------------------------------
    // Behavioral coverage of the generated initial-prompt extension: the
    // generated TypeScript-stripped source is executed on GraalVM
    // Polyglot's embedded JS engine against a mock pi. This repo has no
    // node/npm toolchain, so a JVM-embedded engine is the only JS runtime
    // available here.
    // The Buffer shim is identity on purpose: base64 transport is NOT
    // exercised here -- it is covered Java-side by
    // anImplementationPromptSurvivesBase64EnvironmentTransport and
    // decodedInitialPrompt.
    // ------------------------------------------------------------------

    /**
     * Shared JS harness for one extension run: recording mock pi, identity
     * Buffer, mock console (warns land in {@code __warns}), and a
     * recording {@code setTimeout} that never runs the callback inline --
     * the test runs the deferred submission explicitly, which also pins
     * the design's preserved deferral rule. {@code clearTimeout} makes a
     * re-armed timer's callback permanently unrunnable, matching the
     * runtime the extension actually executes on.
     */
    private static final String EXTENSION_HARNESS = """
            var __sent = [];
            var __warns = [];
            var __deferred = [];
            var __handlers = {};
            var __failures = [];
            function expect(cond, msg) { if (!cond) __failures.push(String(msg)); }
            console = {
              warn: function () { __warns.push(Array.prototype.join.call(arguments, " ")); },
              log: function () {},
              error: function () {}
            };
            var Buffer = { from: function (s, enc) { return { toString: function (e) { return s; } }; } };
            var process = { env: {} };
            var __timers = {};
            var __nextTimerId = 0;
            function setTimeout(cb, ms) { var id = ++__nextTimerId; __timers[id] = cb; __deferred.push(id); return id; }
            function clearTimeout(id) { delete __timers[id]; }
            var pi = {
              on: function (name, handler) { (__handlers[name] = __handlers[name] || []).push(handler); },
              sendUserMessage: function (message, options) { __sent.push({ message: message, options: options }); }
            };
            function fireSessionStart() { if (__handlers.session_start) __handlers.session_start[0](); }
            function fireModelSelect() { (__handlers.model_select || []).forEach(function (h) { h({}); }); }
            function fireBeforeAgentStart(event) { return __handlers.before_agent_start[0](event); }
            function runDeferred(i) { var id = __deferred[i]; var cb = __timers[id]; if (cb) { delete __timers[id]; cb(); } }
            """;

    /** Injected JS constants so the scenario scripts compare against real values. */
    private static String scenarioConstants(String framing, String task) {
        return "var FRAMING_TEXT = " + jsString(framing) + ";\n"
                + "var TASK_TEXT = " + jsString(task) + ";\n"
                + "var SEPARATOR_TEXT = " + jsString(CreateContext.TASK_SEPARATOR) + ";\n";
    }

    /** A JS string literal for an arbitrary Java string. */
    private static String jsString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    /**
     * Strips the four TypeScript-only constructs from the generated
     * extension source so it loads as plain JS. Each strip is anchored:
     * a future TEMPLATE rewrite that drops or renames one fails loudly
     * here instead of silently testing a stale harness.
     */
    private static String stripTypeScript(String source) {
        int importStart = requireExactlyOne(source, "import type {");
        int lineEnd = source.indexOf('\n', importStart);
        assertTrue(lineEnd > importStart, source);
        String stripped = source.substring(0, importStart) + source.substring(lineEnd + 1);

        requireExactlyOne(stripped, "export default function (pi: ExtensionAPI) {");
        stripped = stripped.replace("export default function (pi: ExtensionAPI) {", "function extension(pi) {");

        requireExactlyOne(stripped, "let prompt: string;");
        stripped = stripped.replace("let prompt: string;", "let prompt;");

        requireExactlyOne(stripped, "catch (e: any) {");
        stripped = stripped.replace("catch (e: any) {", "catch (e) {");
        return stripped;
    }

    private static int requireExactlyOne(String haystack, String needle) {
        int first = haystack.indexOf(needle);
        assertTrue(first >= 0, "expected exactly one occurrence of " + needle + " in:\n" + haystack);
        assertTrue(haystack.indexOf(needle, first + 1) < 0,
                "expected exactly one occurrence of " + needle + " in:\n" + haystack);
        return first;
    }

    /**
     * Loads the generated extension with {@code prompt} pre-set in the
     * mock environment, fires {@code session_start} (the extension only
     * schedules its deferred submission there), then evaluates the
     * scenario script and surfaces every {@code expect} failure as a
     * JUnit assertion failure.
     */
    private void runExtensionScenario(String prompt, String scenarioJs) {
        runExtensionScenario(prompt, scenarioJs, true);
    }

    /** Same, with {@code fireStartup=false} leaving session_start to the scenario -- for pre-startup ordering. */
    private void runExtensionScenario(String prompt, String scenarioJs, boolean fireStartup) {
        String stripped = stripTypeScript(PiInitialPromptExtensionSource.SOURCE);
        try (Context context = Context.newBuilder("js")
                .option("engine.WarnInterpreterOnly", "false")
                .build()) {
            context.eval("js", EXTENSION_HARNESS);
            context.eval("js", "process.env[\"DRYDOCK_PI_INITIAL_PROMPT\"] = " + jsString(prompt) + ";");
            context.eval("js", stripped);
            context.eval("js", "extension(pi);");
            if (fireStartup) context.eval("js", "fireSessionStart();");
            context.eval("js", scenarioJs);
            Value failures = context.getBindings("js").getMember("__failures");
            int count = (int) failures.getArraySize();
            StringBuilder message = new StringBuilder();
            for (int i = 0; i < count; i++) {
                message.append("\n - ").append(failures.getArrayElement(i).asString());
            }
            assertEquals(0, count, "scenario failures:" + message);
        }
    }

    /**
     * The split happens at the FIRST occurrence of the separator only:
     * the task half keeps a second separator's remainder verbatim, and
     * the framing half excludes the separator and is trimmed.
     */
    @Test
    void theGeneratedInitialPromptExtensionSplitsOnTheFirstSeparator() {
        String framing = "Drydock framing rules. Clarify first, keep the task scoped.";
        String task = "Add a farewell method";
        String prompt = framing + CreateContext.TASK_SEPARATOR + "\n" + task
                + "\n" + CreateContext.TASK_SEPARATOR + " ignored";
        runExtensionScenario(prompt, scenarioConstants(framing, task) + """
                expect(__deferred.length === 1, "submission deferred once");
                expect(__sent.length === 0, "nothing submitted before the deferred callback runs");
                runDeferred(0);
                expect(__sent.length === 1, "exactly one submission after the deferral");
                expect(__sent[0].message === "Add a farewell method\\n" + SEPARATOR_TEXT + " ignored",
                        "task half is the remainder after the FIRST separator, verbatim: " + JSON.stringify(__sent[0].message));
                var m = fireBeforeAgentStart({ messageType: "user" });
                expect(m && m.message && m.message.customType === "drydock.task-framing",
                        "first user run returns the framing custom message");
                expect(m.message.display === false, "framing is non-displaying");
                expect(m.message.content === FRAMING_TEXT, "framing content is the framing half");
                expect(m.message.content.indexOf(SEPARATOR_TEXT) < 0, "framing half excludes the separator");
                expect(!fireBeforeAgentStart({ messageType: "user" }), "second user run returns nothing");
                expect(__warns.length === 0, "no warns on the happy path");
                """);
    }

    /** The framing custom message is emitted exactly once, with display:false. */
    @Test
    void theGeneratedInitialPromptExtensionEmitsTheFramingExactlyOnce() {
        String framing = "Drydock framing rules.";
        String task = "Do the thing";
        String prompt = framing + CreateContext.TASK_SEPARATOR + "\n" + task;
        runExtensionScenario(prompt, scenarioConstants(framing, task) + """
                runDeferred(0);
                expect(__sent.length === 1 && __sent[0].message === TASK_TEXT, "task submitted once, verbatim");
                var m = fireBeforeAgentStart({ messageType: "user" });
                expect(m && m.message && m.message.customType === "drydock.task-framing"
                        && m.message.display === false && m.message.content === FRAMING_TEXT,
                        "first user run carries the non-displaying framing custom message");
                expect(!fireBeforeAgentStart({ messageType: "user" }), "the second user run gets nothing");
                expect(__warns.length === 0, "no warns on the happy path");
                """);
    }

    /** A non-user event returns nothing and does NOT consume the pending flag. */
    @Test
    void theGeneratedInitialPromptExtensionKeepsThePendingFlagOnNonUserRuns() {
        String framing = "Drydock framing rules.";
        String task = "Do the thing";
        String prompt = framing + CreateContext.TASK_SEPARATOR + "\n" + task;
        runExtensionScenario(prompt, scenarioConstants(framing, task) + """
                runDeferred(0);
                expect(!fireBeforeAgentStart({ messageType: "custom" }), "a non-user event returns nothing");
                var m = fireBeforeAgentStart({ messageType: "user" });
                expect(m && m.message && m.message.customType === "drydock.task-framing",
                        "the pending flag survives the non-user event and the next user run still carries the framing");
                """);
    }

    /** A separator-less prompt is submitted whole, and no framing is ever emitted. */
    @Test
    void theGeneratedInitialPromptExtensionPassesSeparatorlessPromptsThrough() {
        runExtensionScenario("just do it", scenarioConstants("", "just do it") + """
                runDeferred(0);
                expect(__sent.length === 1 && __sent[0].message === "just do it", "separator-less prompt submitted whole");
                expect(!fireBeforeAgentStart({ messageType: "user" }), "no framing for a separator-less prompt");
                """);
    }

    /** A non-blank prompt whose task half is empty is dropped, visibly. */
    @Test
    void theGeneratedInitialPromptExtensionDropsAnEmptyTaskVisibly() {
        String framing = "Drydock framing rules.";
        String prompt = framing + CreateContext.TASK_SEPARATOR + "  \n";
        runExtensionScenario(prompt, scenarioConstants(framing, "") + """
                expect(__deferred.length === 0, "no submission scheduled for an empty task half");
                expect(__sent.length === 0, "nothing submitted");
                expect(__warns.length === 1 && __warns[0].indexOf("framing but no task") >= 0,
                        "the drop is visible: " + JSON.stringify(__warns));
                """);
    }

    /** A prompt starting with the separator submits the task, but emits no framing. */
    @Test
    void theGeneratedInitialPromptExtensionSubmitsWithEmptyFraming() {
        String task = "Do the thing";
        String prompt = CreateContext.TASK_SEPARATOR + "\n" + task;
        runExtensionScenario(prompt, scenarioConstants("", task) + """
                runDeferred(0);
                expect(__sent.length === 1 && __sent[0].message === TASK_TEXT, "task still submitted when framing is empty");
                expect(!fireBeforeAgentStart({ messageType: "user" }), "empty framing emits nothing");
                """);
    }

    /**
     * Expansion is on ONLY for a single-line task starting with '/'
     * (mirroring the composer's one-liner rule): a plain task never
     * expands, and a multi-line task that merely starts with '/' is a
     * framed task, not a command.
     */
    @Test
    void theGeneratedInitialPromptExtensionExpandsOnlySingleLineSlashCommands() {
        String framing = "Drydock framing rules.";
        runExtensionScenario("/clear", scenarioConstants("", "/clear") + """
                runDeferred(0);
                expect(__sent[0].options.expandPromptTemplates === true, "single-line '/' task expands");
                """);
        String plain = "Fix the bug.\n\nCarefully.";
        runExtensionScenario(framing + CreateContext.TASK_SEPARATOR + "\n" + plain,
                scenarioConstants(framing, plain) + """
                runDeferred(0);
                expect(__sent[0].options.expandPromptTemplates === false, "a task without '/' does not expand");
                """);
        String multiline = "/plan\nstep two";
        runExtensionScenario(framing + CreateContext.TASK_SEPARATOR + "\n" + multiline,
                scenarioConstants(framing, multiline) + """
                runDeferred(0);
                expect(__sent[0].options.expandPromptTemplates === false,
                        "a multi-line '/' task is a framed task, not a command");
                """);
    }

    /** A genuinely blank prompt is dropped silently, without a warn. */
    @Test
    void theGeneratedInitialPromptExtensionDropsABlankPromptSilently() {
        runExtensionScenario("   \n\t", scenarioConstants("", "") + """
                expect(__deferred.length === 0, "no submission scheduled for a blank prompt");
                expect(__sent.length === 0, "blank prompt dropped");
                expect(__warns.length === 0, "blank prompt dropped silently, without a warn");
                """);
    }

    /**
     * A model_select during the settle window re-arms the submission: the
     * first timer's callback becomes unrunnable and only the re-armed one
     * submits. This is the cost-router race pin -- its async session_start
     * handler restores cost-router/auto by emitting model_select, and the
     * run must not start until that restore has gone quiet.
     */
    @Test
    void theGeneratedInitialPromptExtensionRearmsOnAModelSelectDuringTheSettleWindow() {
        runExtensionScenario("Do the thing", scenarioConstants("", "Do the thing") + """
                expect(__deferred.length === 1, "runExtensionScenario armed the settle timer");
                fireModelSelect();
                expect(__deferred.length === 2, "model_select re-arms a second timer");
                runDeferred(0);
                expect(__sent.length === 0, "the re-armed-away timer's callback is dead");
                runDeferred(1);
                expect(__sent.length === 1 && __sent[0].message === "Do the thing", "the settle timer submits once");
                fireModelSelect();
                expect(__sent.length === 1, "a model_select after submission never resubmits");
                expect(__deferred.length === 2, "no further timer is armed after submission");
                """);
    }

    /** A model_select before session_start schedules nothing; submission arms only at session_start. */
    @Test
    void theGeneratedInitialPromptExtensionSchedulesNothingBeforeSessionStart() {
        runExtensionScenario("Do the thing", scenarioConstants("", "Do the thing") + """
                fireModelSelect();
                expect(__deferred.length === 0, "a pre-session_start model_select arms nothing");
                fireSessionStart();
                expect(__deferred.length === 1, "session_start arms the settle timer");
                runDeferred(0);
                expect(__sent.length === 1, "the settle timer submits once");
                """, false);
    }

    /** The state words and the events that produce them, matching the Claude hook's contract. */
    @Test
    void theActivityExtensionMirrorsTheClaudeStateContract() {
        String source = PiActivityExtensionSource.SOURCE;
        assertTrue(source.contains("delete process.env.DRYDOCK_ACTIVITY_DIR"), source);
        assertTrue(source.contains("pi.on(\"before_agent_start\""), source);
        assertTrue(source.contains("pi.on(\"input\""), source);
        assertTrue(source.contains("pi.on(\"ui_prompt_start\""), source);
        assertTrue(source.contains("pi.on(\"ui_prompt_end\""), source);
        assertTrue(source.contains("pi.on(\"agent_settled\""), source);
        assertTrue(source.contains("pi.on(\"session_shutdown\""), source);
        assertTrue(source.contains("Write-then-rename"), source);
    }

    /** Attention reporting rides every launch -- create and resume, with or without MCP. */
    @Test
    void anActivityExtensionRidesEveryLaunch(@TempDir Path state) throws Exception {
        PiAgentProvider p = bridgeProvider(state);
        Path extension = state.resolve("pi").resolve("drydock-activity.ts");

        String create = p.buildCreateCommand(new CreateContext("s", "x", Path.of("/repo"),
                Optional.empty(), Optional.empty())).command();
        assertTrue(create.contains("DRYDOCK_ACTIVITY_DIR='" + state.resolve("activity") + "' "), create);
        assertTrue(create.contains(" -e '" + extension + "'"), create);
        assertEquals(PiActivityExtensionSource.SOURCE, Files.readString(extension));

        String resume = p.buildResumeCommand(new ResumeContext(Optional.of("019f9072-abc"),
                Optional.empty(), Path.of("/repo"), Optional.empty(), Optional.empty())).command();
        assertTrue(resume.contains("DRYDOCK_ACTIVITY_DIR='" + state.resolve("activity") + "' "), resume);
        assertTrue(resume.contains(" -e '" + extension + "'"), resume);
    }

    private static String decodedInitialPrompt(String command) {
        String marker = "DRYDOCK_PI_INITIAL_PROMPT='";
        int start = command.indexOf(marker);
        assertTrue(start >= 0, command);
        start += marker.length();
        int end = command.indexOf('\'', start);
        assertTrue(end > start, command);
        return new String(Base64.getDecoder().decode(command.substring(start, end)), StandardCharsets.UTF_8);
    }
}
