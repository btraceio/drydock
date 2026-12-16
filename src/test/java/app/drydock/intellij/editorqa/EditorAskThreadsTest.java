package app.drydock.intellij.editorqa;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import app.drydock.domain.ManagedSessionId;
import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.state.json.JsonValue;

/** The pure conversion-closed checks: a converted thread freezes, and a draft on it is refused. */
class EditorAskThreadsTest {

    private static EditorAskRecord ask(String question, String answer, EditorAskDiffOrigin side) {
        // atRevision carries both the side and the revision digest of a review ask's anchor.
        JsonValue anchor = side.atRevision("the whole document");
        return new EditorAskRecord(EditorAskRecord.newId(), 1, ManagedSessionId.newId(), "src/A.java",
                new EditorAskRecord.TextRange(6, 12, 1, 6, 1, 12), "answer", question,
                Instant.parse("2026-01-01T00:00:00Z"), EditorAskRecord.Status.ANSWERED, null, answer,
                Instant.parse("2026-01-01T00:00:01Z"), anchor);
    }

    private static String headDigest() {
        return EditorAskDiffOrigin.documentDigest("the whole document");
    }

    @Test
    void frozenThreadIsAnyConvertedRecord() {
        EditorAskRecord answer = ask("why?", "because", EditorAskDiffOrigin.HEAD);
        assertFalse(EditorAskThreads.frozen(List.of(answer)));
        assertTrue(EditorAskThreads.frozen(List.of(answer, answer.withConverted())));
    }

    @Test
    void convertedAtMatchesTheSameSelectionSideAndRevision() {
        EditorAskRecord converted = ask("why?", "because", EditorAskDiffOrigin.HEAD).withConverted();
        assertTrue(EditorAskThreads.convertedAt(List.of(converted), "src/A.java", 6, 12, "answer",
                EditorAskDiffOrigin.HEAD, headDigest()));
        // A different side, revision or selection is another conversation: open.
        assertFalse(EditorAskThreads.convertedAt(List.of(converted), "src/A.java", 6, 12, "answer",
                EditorAskDiffOrigin.BASE, headDigest()));
        assertFalse(EditorAskThreads.convertedAt(List.of(converted), "src/A.java", 6, 12, "answer",
                EditorAskDiffOrigin.HEAD, "other revision"));
        assertFalse(EditorAskThreads.convertedAt(List.of(converted), "src/A.java", 0, 12, "answer",
                EditorAskDiffOrigin.HEAD, headDigest()));
        assertFalse(EditorAskThreads.convertedAt(List.of(converted), "src/A.java", 6, 12, "other",
                EditorAskDiffOrigin.HEAD, headDigest()));
    }

    @Test
    void unconvertedRecordsNeverBlockADraft() {
        EditorAskRecord plain = ask("why?", "because", EditorAskDiffOrigin.HEAD);
        assertFalse(EditorAskThreads.convertedAt(List.of(plain), "src/A.java", 6, 12, "answer",
                EditorAskDiffOrigin.HEAD, headDigest()));
    }
}
