package app.drydock.agent.providers.pi.internal;

import app.drydock.process.OwnerOnlyFiles;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PiExtensionInstallerTest {

    @Test
    void writesTheSourceOwnerOnlyInAnOwnerOnlyDirectory(@TempDir Path state) throws IOException {
        Path written = new PiExtensionInstaller(state).install();

        assertEquals(state.resolve("pi").resolve("drydock-mcp.ts"), written);
        assertEquals(PiMcpExtensionSource.SOURCE, Files.readString(written));
        assumeTrue(OwnerOnlyFiles.posix(written), "POSIX permissions only exist on a POSIX filesystem");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(written)));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(written.getParent())));
    }

    @Test
    void rewriteReplacesStaleContentAndLeavesNoTempFile(@TempDir Path state) throws IOException {
        PiExtensionInstaller installer = new PiExtensionInstaller(state);
        Path written = installer.install();
        Files.writeString(written, "// stale from an older drydock");

        installer.install();

        assertEquals(PiMcpExtensionSource.SOURCE, Files.readString(written));
        try (var entries = Files.list(written.getParent())) {
            assertEquals(List.of("drydock-mcp.ts"),
                    entries.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void tightensADirectoryLeftLooseByAnEarlierRun(@TempDir Path state) throws IOException {
        Path dir = Files.createDirectories(state.resolve("pi"));
        assumeTrue(OwnerOnlyFiles.posix(dir), "POSIX permissions only exist on a POSIX filesystem");
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));

        new PiExtensionInstaller(state).install();

        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
    }

    @Test
    void concurrentInstallsAllSucceedAndAgreeOnTheContent(@TempDir Path state) throws Exception {
        PiExtensionInstaller installer = new PiExtensionInstaller(state);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Path>> calls = java.util.Collections.nCopies(8, installer::install);
            for (Future<Path> f : pool.invokeAll(calls)) {
                assertEquals(state.resolve("pi").resolve("drydock-mcp.ts"), f.get());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(PiMcpExtensionSource.SOURCE, Files.readString(state.resolve("pi").resolve("drydock-mcp.ts")));
    }

    @Test
    void anUnwritableStateDirectoryThrowsRatherThanReturningAPathToNothing(@TempDir Path state) throws IOException {
        Path readOnly = Files.createDirectories(state.resolve("locked"));
        assumeTrue(OwnerOnlyFiles.posix(readOnly), "POSIX permissions only exist on a POSIX filesystem");
        Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertThrows(IOException.class, () -> new PiExtensionInstaller(readOnly).install());
        } finally {
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void theSourceIsAPlausibleExtension() {
        assertTrue(PiMcpExtensionSource.SOURCE.contains("registerTool"),
                "the session tools must be direct proxies: an MCP extension that"
                        + " replaced Pi's built-in MCP support (pi-mcp-adapter) gives"
                        + " extension-registered servers no direct tools and ignores"
                        + " exposure: \"direct\"");
        assertTrue(PiMcpExtensionSource.SOURCE.contains("fetch("),
                "the proxy transport is the bridge's own localhost fetch, not an MCP client");
        assertTrue(PiMcpExtensionSource.SOURCE.contains("DRYDOCK_MCP_CONFIG"),
                "the bridge must load the session-scoped HTTP config");
        assertTrue(PiMcpExtensionSource.SOURCE.contains("DRYDOCK_STDIO_MCP_SERVERS"),
                "the IDE-hosted stdio servers ride the same bridge");
        assertTrue(PiMcpExtensionSource.SOURCE.contains("registerMcpServer"),
                "the stdio servers have no direct-tool requirement and stay on Pi's native registration");
        assertTrue(PiMcpExtensionSource.SOURCE.contains("pi-mcp-adapter:runtime-register:v1"),
                "the IDE server must register through the adapter's runtime-register event:"
                        + " Pi's own config translation drops literalEnv, and without it the adapter"
                        + " interpolates ${NAME} and runs a leading ! as a secret command"
                        + " in the literal worktree path");
        assertTrue(PiMcpExtensionSource.SOURCE.contains("literalEnv: true"),
                "the IDE server's env values are literals, not adapter templates");
        assertTrue(PiMcpExtensionSource.SOURCE.contains("refusing to register a server whose routing values could be rewritten"),
                "without the adapter, env values the built-in templates could touch"
                        + " (a $ or a leading !) must not pass silently: a rewritten"
                        + " IJ_MCP_SERVER_PROJECT_PATH routes another project's answers"
                        + " into this session, and a leading ! is arbitrary execution");
        assertTrue(PiMcpExtensionSource.SOURCE.contains("ide_search_symbol"),
                "the curated IDE tools must be declared to the model directly:"
                        + " invisible tools are never used, and the agent greps instead");
        assertTrue(PiMcpExtensionSource.SOURCE.contains("ideInstructions"),
                "the system prompt must point at the IDE tools and the rest of the toolset");
    }

    @Test
    void theEvalExtensionIsWrittenBesideMcpOwnerOnly(@TempDir Path state) throws IOException {
        Path written = PiExtensionInstaller.eval(state).install();

        assertEquals(state.resolve("pi").resolve("drydock-eval.ts"), written);
        assertEquals(PiEvalExtensionSource.SOURCE, Files.readString(written));
        assumeTrue(OwnerOnlyFiles.posix(written), "POSIX permissions only exist on a POSIX filesystem");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(written)));
    }

    @Test
    void theInitialPromptExtensionIsWrittenBesideTheBridgeOwnerOnly(@TempDir Path state) throws IOException {
        Path written = PiExtensionInstaller.initialPrompt(state).install();

        assertEquals(state.resolve("pi").resolve("drydock-initial-prompt.ts"), written);
        assertEquals(PiInitialPromptExtensionSource.SOURCE, Files.readString(written));
        assumeTrue(OwnerOnlyFiles.posix(written), "POSIX permissions only exist on a POSIX filesystem");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(written)));
    }
}
