package app.drydock.babysit;

import java.util.Objects;

/**
 * A live, non-persisted monitoring or delivery problem on an active
 * babysitting engagement, surfaced on the watched session's {@code babysat}
 * chip and tooltip so a broken poll (404, auth failure, missing {@code gh})
 * never silently looks {@code watching}.
 */
public record BabysitProblem(Kind kind, String message) {

    public enum Kind {
        /** A poll, git write-check, or wake attempt failed and is backing off. */
        ERROR,
        /** Polling is paused because {@code gh} is unavailable. */
        PAUSED
    }

    public BabysitProblem {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(message, "message");
    }

    public static BabysitProblem error(String message) {
        return new BabysitProblem(Kind.ERROR, message);
    }

    public static BabysitProblem paused(String message) {
        return new BabysitProblem(Kind.PAUSED, message);
    }

    /** The one-word state label for chips and tooltips. */
    public String stateWord() {
        return switch (kind) {
            case ERROR -> "error";
            case PAUSED -> "paused";
        };
    }
}
