package app.drydock.process;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExecutableNamesTest {

    private static final Path DIR = Path.of("bin");

    @Test
    void unixLooksForTheBareName() {
        assertEquals(List.of(DIR.resolve("git")), ExecutableNames.candidates(DIR, "git", "Mac OS X", ".EXE"));
        assertEquals(List.of(DIR.resolve("git")), ExecutableNames.candidates(DIR, "git", "Linux", null));
    }

    @Test
    void windowsTriesEveryPathextExtensionInOrderThenTheBareName() {
        assertEquals(List.of(DIR.resolve("gh.exe"), DIR.resolve("gh.cmd"), DIR.resolve("gh")),
                ExecutableNames.candidates(DIR, "gh", "Windows 11", ".EXE;.CMD"));
    }

    @Test
    void windowsWithoutPathextUsesTheSystemDefault() {
        assertEquals(List.of(DIR.resolve("claude.com"), DIR.resolve("claude.exe"), DIR.resolve("claude.bat"),
                        DIR.resolve("claude.cmd"), DIR.resolve("claude")),
                ExecutableNames.candidates(DIR, "claude", "Windows 10", " "));
    }

    @Test
    void malformedPathextEntriesAreSkipped() {
        assertEquals(List.of(DIR.resolve("git.exe"), DIR.resolve("git")),
                ExecutableNames.candidates(DIR, "git", "Windows Server 2025", ";.;EXE; .Exe ;"));
    }
}
