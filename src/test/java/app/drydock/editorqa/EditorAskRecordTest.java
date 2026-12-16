package app.drydock.editorqa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import app.drydock.domain.ManagedSessionId;

/**
 * The one-way converted marker survives every wither: adoption, anchor
 * refresh and any late status rewrite must never reopen a closed
 * conversation.
 */
class EditorAskRecordTest {

    private static EditorAskRecord answered() {
        return new EditorAskRecord(EditorAskRecord.newId(), 1, ManagedSessionId.newId(), "src/A.java",
                new EditorAskRecord.TextRange(3, 9, 0, 3, 1, 2), "sel", "why?",
                Instant.parse("2026-01-01T00:00:00Z"), EditorAskRecord.Status.ANSWERED, null, "because",
                Instant.parse("2026-01-01T00:00:01Z"), null).withConverted();
    }

    @Test
    void convertedSurvivesAdoptionAndAnchorRefresh() {
        EditorAskRecord converted = answered();
        assertTrue(converted.withOwner(ManagedSessionId.newId()).converted());
        assertTrue(converted.withAnchor(null).converted());
        assertTrue(converted.withConverted().converted());
    }

    @Test
    void unconvertedRecordsStayUnconvertedThroughTheSameWithers() {
        EditorAskRecord plain = new EditorAskRecord(EditorAskRecord.newId(), 1, ManagedSessionId.newId(), "src/A.java",
                new EditorAskRecord.TextRange(3, 9, 0, 3, 1, 2), "sel", "why?",
                Instant.parse("2026-01-01T00:00:00Z"), EditorAskRecord.Status.ACCEPTED, null, null, null, null);
        assertEquals(false, plain.withOwner(ManagedSessionId.newId()).converted());
        assertEquals(false, plain.withAnchor(null).converted());
        assertEquals(false, plain.settled(EditorAskRecord.Status.NO_ANSWER, "because").converted());
        assertEquals(false, plain.answered("because", Instant.parse("2026-01-01T00:00:01Z")).converted());
    }
}
