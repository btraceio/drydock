package app.drydock.domain;

/**
 * What a running session's Claude is currently doing, as reported by the
 * hooks installed by {@code app.drydock.agent.providers.claude.internal.ClaudeHookInstaller}.
 *
 * <p>Deliberately orthogonal to {@link SessionStatus}, which models the
 * terminal process lifecycle (launched, exited, failed). The two answer
 * different questions and change on different schedules: a session is
 * {@link SessionStatus#RUNNING} for its entire life while cycling through
 * every value here many times. Folding them into one enum would multiply
 * out to states no caller wants ("exited but busy").</p>
 *
 * <p>Not persisted. Activity is a property of a live process, and a value
 * restored from disk after a restart could only ever be a lie -- the same
 * reasoning that makes {@code SessionManager} normalize stale RUNNING
 * statuses to INACTIVE on load.</p>
 */
public enum SessionActivity {

    /** No live signal: never launched, already exited, or hooks unavailable. */
    UNKNOWN,

    /** Claude finished its turn and is sitting at the prompt. */
    IDLE,

    /** Claude is working -- generating, or running tools. */
    BUSY,

    /**
     * Claude is sitting idle at the prompt past the attention delay
     * ({@code idle_prompt} / Pi's idle timer): worth a "needs you" badge for
     * a human, yet still sitting at the prompt and safe to submit a
     * programmatic wake prompt to (unlike {@link #NEEDS_ATTENTION}).
     */
    IDLE_ATTENTION,

    /**
     * Claude is blocked on a human at a permission or interactive UI prompt:
     * worth a badge AND unsafe to type a programmatic wake prompt into.
     */
    NEEDS_ATTENTION;

    /** Whether this state should wear the "needs you" badge / notification. */
    public boolean needsHumanAttention() {
        return this == NEEDS_ATTENTION || this == IDLE_ATTENTION;
    }

    /** Whether the agent is sitting at its prompt and safe for programmatic prompt submission. */
    public boolean readyForPrompt() {
        return this == IDLE || this == IDLE_ATTENTION;
    }

    /** Maps a state word written by the hook script; unrecognized input is {@link #UNKNOWN}. */
    public static SessionActivity fromStateWord(String word) {
        if (word == null) {
            return UNKNOWN;
        }
        return switch (word.strip()) {
            case "busy" -> BUSY;
            case "idle" -> IDLE;
            case "idle_attention" -> IDLE_ATTENTION;
            case "attention" -> NEEDS_ATTENTION;
            default -> UNKNOWN;
        };
    }
}
