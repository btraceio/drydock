package app.drydock.agent.providers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranscriptTailTest {

    @Test
    void aShortFileIsReturnedInFull(@TempDir Path root) throws Exception {
        Path transcript = root.resolve("s.jsonl");
        Files.writeString(transcript, "{\"n\":1}\n{\"n\":2}\n");

        assertEquals(List.of("{\"n\":1}", "{\"n\":2}"), TranscriptTail.lines(transcript, 64));
    }

    @Test
    void aTailCutMidFileDropsItsOwnPartialFirstRow(@TempDir Path root) throws Exception {
        Path transcript = root.resolve("s.jsonl");
        Files.writeString(transcript, "{\"n\":1}\n{\"n\":2}\n{\"n\":3}\n");
        byte[] all = Files.readAllBytes(transcript);

        List<String> lines = TranscriptTail.lines(transcript, 12);
        // The window is the last 12 bytes: it starts inside some row, and that
        // partial row must not come back as if it were complete.
        assertTrue(lines.size() <= 2, "a 12-byte window of three 8-ish byte rows holds at most two complete ones");
        assertEquals("{\"n\":3}", lines.getLast());
    }

    @Test
    void aTailWindowStartingOnARowBoundaryKeepsItsCompleteFirstRow(@TempDir Path root) throws Exception {
        Path transcript = root.resolve("s.jsonl");
        // Three 8-byte rows: a 16-byte window starts exactly after the first row's newline.
        Files.writeString(transcript, "{\"n\":1}\n{\"n\":2}\n{\"n\":3}\n");

        assertEquals(List.of("{\"n\":2}", "{\"n\":3}"), TranscriptTail.lines(transcript, 16),
                "a boundary-aligned window holds two whole rows; neither is partial");
    }

    @Test
    void aTailWindowStartingMidRowDropsExactlyThatRow(@TempDir Path root) throws Exception {
        Path transcript = root.resolve("s.jsonl");
        Files.writeString(transcript, "{\"n\":1}\n{\"n\":2}\n{\"n\":3}\n");

        assertEquals(List.of("{\"n\":3}"), TranscriptTail.lines(transcript, 12),
                "the window starts inside row 2: only that partial row is dropped");
    }

    @Test
    void aRowWiderThanTheTailIsSimplyAbsentNotPartial(@TempDir Path root) throws Exception {
        Path transcript = root.resolve("s.jsonl");
        Files.writeString(transcript, "{\"padding\":\"" + "x".repeat(200) + "\",\"model\":\"m\"}\n");

        assertEquals(List.of(), TranscriptTail.lines(transcript, 16),
                "the one row does not fit the tail: nothing, never a cut row");
    }

    @Test
    void anUnreadableFileAnswersNoLinesNeverThrows(@TempDir Path root) {
        assertEquals(List.of(), TranscriptTail.lines(root.resolve("missing.jsonl"), 64));
    }

    @Test
    void windowsLineEndingsAreNormalized(@TempDir Path root) throws Exception {
        Path transcript = root.resolve("s.jsonl");
        Files.write(transcript, "{\"n\":1}\r\n{\"n\":2}\r\n".getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of("{\"n\":1}", "{\"n\":2}"), TranscriptTail.lines(transcript, 64));
    }

    @Test
    void aBlankFileAnswersNoLines(@TempDir Path root) throws IOException {
        assertEquals(List.of(), TranscriptTail.lines(Files.createFile(root.resolve("s.jsonl")), 64));
    }
}
