package app.drydock.git;

import app.drydock.process.ExecutableNames;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GhExecutableLocatorTest {

    @Test
    void checksDogbrewShimBeforePathAndOrdinaryFallbacks() {
        List<Path> candidates = GhExecutableLocator.searchOrder(
                String.join(File.pathSeparator, "/custom/bin", "/usr/local/bin"));

        // Each PATH directory contributes every name gh can have on this host
        // (gh.exe, gh.cmd, … on Windows; the bare name elsewhere), in order.
        List<Path> expected = new ArrayList<>();
        expected.add(Path.of("/opt/dogbrew/shims/bin/gh"));
        expected.addAll(ExecutableNames.candidates(Path.of("/custom/bin"), "gh"));
        expected.addAll(ExecutableNames.candidates(Path.of("/usr/local/bin"), "gh"));
        expected.add(Path.of("/opt/homebrew/bin/gh"));
        assertEquals(expected, candidates);
    }
}
