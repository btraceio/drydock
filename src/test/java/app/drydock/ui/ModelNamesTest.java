package app.drydock.ui;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ModelNamesTest {

    @Test
    void aProviderQualifiedStampedIdKeepsOnlyItsFamilyName() {
        assertEquals(Optional.of("claude-sonnet-4-6"), ModelNames.token("anthropic/claude-sonnet-4-6-20251022"));
        assertEquals(Optional.of("gpt-5.2"), ModelNames.token("aigw/gpt-5.2"));
        assertEquals(Optional.of("gpt-5.2-codex"), ModelNames.token("aigw/gpt-5.2-codex"));
    }

    @Test
    void aPlainIdStaysVerbatim() {
        assertEquals(Optional.of("opus-4.6"), ModelNames.token("opus-4.6"));
        assertEquals(Optional.of("gemini-2.5-flash-002"), ModelNames.token("google/gemini-2.5-flash-002"),
                "a short numeric suffix is not a date stamp: it stays");
    }

    @Test
    void nothingToShowAnswersEmptySoTheRowHidesTheToken() {
        assertEquals(Optional.empty(), ModelNames.token(null));
        assertEquals(Optional.empty(), ModelNames.token("  "));
        assertEquals(Optional.empty(), ModelNames.token("anthropic/"));
    }
}
