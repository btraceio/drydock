package app.drydock.ui;

import java.util.Optional;

/**
 * The compact model token a session row shows next to its harness: the raw
 * transcript id is provider-qualified and often date-stamped
 * ({@code anthropic/claude-opus-4-6-20251101}), too wide for a badge, so the
 * token drops the provider path prefix and the trailing date stamp and keeps
 * the rest verbatim — the family name the human actually chose, never a
 * renamed or re-derived id the tooltip then disagrees with.
 */
public final class ModelNames {

    private ModelNames() {
    }

    /**
     * The display token of {@code modelId}: the id after any {@code /}
     * prefix and a trailing {@code -YYYYMMDD} stamp are dropped. Empty when
     * nothing remains — the caller hides the model rather than showing a
     * blank token.
     */
    public static Optional<String> token(String modelId) {
        if (modelId == null) {
            return Optional.empty();
        }
        String name = modelId.strip();
        int slash = name.indexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.length() > 9 && name.matches(".*-\\d{8}")) {
            name = name.substring(0, name.length() - 9);
        }
        return name.isBlank() ? Optional.empty() : Optional.of(name);
    }
}
