package app.drydock.process;

import app.drydock.app.LoginShellEnvironment;
import app.drydock.testing.FakeProgram;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessRunnerTest {

    @Test
    void theNullDeviceIsNulOnWindowsAndDevNullElsewhere() {
        assertEquals(new File("NUL"), ProcessRunner.nullDevice("Windows 11"));
        assertEquals(new File("/dev/null"), ProcessRunner.nullDevice("Mac OS X"));
        assertEquals(new File("/dev/null"), ProcessRunner.nullDevice("Linux"));
    }

    @Test
    void aChildWithDiscardedInputStartsOnThisHost() throws Exception {
        // The JVM running this test is the one executable every host has, under a name ProcessBuilder finds.
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessResult result = ProcessRunner.run(List.of(java, "-version"),
                new ProcessRunner.Options(null, Duration.ofSeconds(60), true, Map.of()));

        assertEquals(0, result.exitCode(), result.stderr());
    }

    @Test
    void capturesExitCodeAndBothStreams() throws Exception {
        ProcessResult result = ProcessRunner.run(FakeProgram.command("streams", "out", "err", "3"),
                null, Duration.ofSeconds(30));

        assertEquals(3, result.exitCode());
        assertEquals("out", result.stdout().strip());
        assertEquals("err", FakeProgram.withoutJvmNotices(result.stderr()).strip());
    }

    @Test
    void runsInTheGivenWorkingDirectory(@TempDir Path dir) throws Exception {
        ProcessResult result = ProcessRunner.run(FakeProgram.command("pwd"), dir, Duration.ofSeconds(30));

        assertEquals(0, result.exitCode());
        // The same directory, however the child spells it (Windows may hand it the short 8.3 form).
        assertEquals(dir.toRealPath(), Path.of(result.stdout().strip()).toRealPath());
    }

    @Test
    void killsAHungProcessAndThrowsProcessTimeoutException() {
        List<String> command = FakeProgram.command("sleep", "60");
        long start = System.nanoTime();

        ProcessTimeoutException e = assertThrows(ProcessTimeoutException.class,
                () -> ProcessRunner.run(command, null, Duration.ofMillis(500)));

        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMillis < 30_000, "timed out run must not wait for the child (" + elapsedMillis + "ms)");
        assertEquals(command, e.command());
        assertEquals(Duration.ofMillis(500), e.timeout());
    }

    @Test
    void excerptCapsLongText() {
        String longText = "x".repeat(5000);
        String excerpt = ProcessRunner.excerpt(longText);

        assertTrue(excerpt.length() < longText.length());
        assertTrue(excerpt.endsWith("..."));
        assertEquals("short", ProcessRunner.excerpt("  short  "));
    }

    @Test
    void discardInputClosesStdinSoAReaderExitsImmediately() throws Exception {
        // Without discardInput, `cat` blocks on the inherited pipe until the
        // timeout kills it. With it, cat sees EOF at once and exits 0.
        ProcessResult result = ProcessRunner.run(
                FakeProgram.command("cat"),
                new ProcessRunner.Options(null, Duration.ofSeconds(30), true, Map.of()));

        assertEquals(0, result.exitCode());
        assertEquals("", result.stdout());
    }

    @Test
    void environmentEntriesReachTheChild() throws Exception {
        ProcessResult result = ProcessRunner.run(
                FakeProgram.command("env", "DRYDOCK_TEST_VAR"),
                new ProcessRunner.Options(null, Duration.ofSeconds(30), true,
                        Map.of("DRYDOCK_TEST_VAR", "set-by-test")));

        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("set-by-test"), result.stdout());
    }

    @Test
    void boundedRunDrainsButRefusesOversizedOutput() {
        ProcessRunner.Options options = new ProcessRunner.Options(
                null, Duration.ofSeconds(30), true, Map.of());

        IOException failure = assertThrows(IOException.class, () -> ProcessRunner.run(
                FakeProgram.command("repeat", "2048", "x"), options, 1024));

        assertTrue(failure.getMessage().contains("exceeded 1024 bytes"), failure.getMessage());
    }

    @Test
    void aChildRunsWithTheLoginShellsPathUnlessTheCallerSetsOne(@TempDir Path tools) throws Exception {
        // A superset of the real PATH, so the other tests in this JVM still find their tools.
        String original = LoginShellEnvironment.currentRealPath();
        String shell = original + File.pathSeparator + tools;
        LoginShellEnvironment.useShellPath(shell);
        try {
            ProcessResult inherited = ProcessRunner.run(FakeProgram.command("env", "PATH"),
                    null, Duration.ofSeconds(30));
            assertEquals(shell, inherited.stdout(), "the login shell's PATH, not the JVM's");

            String callers = String.join(File.pathSeparator, "/usr/bin", "/bin");
            ProcessResult own = ProcessRunner.run(FakeProgram.command("env", "PATH"),
                    new ProcessRunner.Options(null, Duration.ofSeconds(30), false, Map.of("PATH", callers)));
            assertEquals(callers, own.stdout(), "a caller's PATH wins");
        } finally {
            LoginShellEnvironment.useShellPath(original);
        }
    }

    @Test
    void aBlankShellPathChangesNothing() {
        String before = LoginShellEnvironment.currentRealPath();
        LoginShellEnvironment.useShellPath(" ");
        LoginShellEnvironment.useShellPath(null);
        assertEquals(before, LoginShellEnvironment.currentRealPath());
    }
}
