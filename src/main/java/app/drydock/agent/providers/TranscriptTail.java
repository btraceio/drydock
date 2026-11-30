package app.drydock.agent.providers;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The complete lines of a transcript's tail, for badge-style reads that run
 * per visible session and must stay flat in cost regardless of transcript
 * size.
 *
 * <p>A tail cut mid-file usually starts inside some line; that first partial
 * line is dropped, so every returned line is a complete transcript row. A
 * window that starts exactly on a row boundary keeps its first row: the byte
 * just before the window is peeked, and only a non-newline there marks the
 * first row as partial. The cost is
 * bounded by {@code tailBytes}: a transcript whose model-bearing entries all
 * sit older than the tail simply yields no such line, and the caller answers
 * empty rather than falling back to a whole-file scan — that fallback is
 * exactly the cost this class exists to avoid.</p>
 */
public final class TranscriptTail {

    private TranscriptTail() {
    }

    /**
     * The complete JSONL rows within the last {@code tailBytes} bytes of
     * {@code transcript}. A file of {@code tailBytes} or less is returned in
     * full. Throws nothing for a missing file: callers check existence first
     * and treat an unreadable file as no answer, the same failure class the
     * whole-file scans use.
     */
    public static List<String> lines(Path transcript, int tailBytes) {
        if (tailBytes <= 0) {
            throw new IllegalArgumentException("tailBytes must be positive");
        }
        try (RandomAccessFile file = new RandomAccessFile(transcript.toFile(), "r")) {
            long size = file.length();
            if (size == 0) {
                return List.of();
            }
            int read = (int) Math.min(tailBytes, size);
            byte[] bytes = new byte[read];
            // The byte before the window says whether its first row is whole:
            // a newline there means the window starts on a row boundary.
            boolean cutMidLine = false;
            if (size > read) {
                file.seek(size - read - 1);
                cutMidLine = file.read() != '\n';
            }
            file.seek(size - read);
            int done = 0;
            while (done < read) {
                int got = file.read(bytes, done, read - done);
                if (got < 0) {
                    break;
                }
                done += got;
            }
            return completeLines(new String(bytes, 0, done, StandardCharsets.UTF_8), cutMidLine);
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * A cheap pre-parse filter for rows whose {@code "type"} field is
     * {@code type}, tolerant of the whitespace a JSON writer may put around
     * the colon ({@code "type":"x"} and {@code "type" : "x"} both match). A
     * match is only a candidate: callers still parse the row and check the
     * field, so a false positive costs one parse, never a wrong answer.
     */
    public static Pattern typeField(String type) {
        return Pattern.compile("\"type\"\\s*:\\s*\"" + Pattern.quote(type) + "\"");
    }

    /** The text's newline-separated rows, dropping a partial first row and a trailing empty row. */
    private static List<String> completeLines(String text, boolean cutMidLine) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        while (start <= text.length()) {
            int end = text.indexOf('\n', start);
            String line = end < 0 ? text.substring(start) : text.substring(start, end);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (end >= 0 || !line.isEmpty()) {
                lines.add(line);
            }
            if (end < 0) {
                break;
            }
            start = end + 1;
        }
        if (cutMidLine && !lines.isEmpty()) {
            lines.remove(0);
        }
        return lines;
    }
}
