package app.drydock.babysit;

import app.drydock.domain.SessionActivity;

import java.util.Optional;

/**
 * How the monitor wakes a babysitter with a pointer prompt, decided from
 * what the IDE knows about the babysitter right now. Pure.
 *
 * <p>A running agent is an interactive TUI that stays alive at its prompt
 * after a turn, so it can only be reached by typing into it
 * ({@code submitPrompt}); a resume would refuse because the session is
 * live. That write has no busy check: pasted mid-turn it is queued or
 * garbled by the TUI, and pasted into a permission prompt it answers the
 * prompt. So only a reported {@link SessionActivity#IDLE} is safe -- with
 * one deliberate exception: a harness that ships an activity reporter
 * ({@code reporterExpected}) and still reports nothing is treated as
 * sitting at its prompt. A missing report there means the reporter is not
 * working in that agent process (a launch without it, a failed extension
 * load), not that the agent is working; waiting for a report that will
 * never come held wakes and escalations forever while the agent sat idle
 * at its prompt. The paste itself is the same risk the policy already
 * carries for a hand-prompted race: the harness queues what is typed while
 * it works, and the destructive case -- a permission prompt -- is reported
 * as {@code attention} whenever the reporter works at all. A harness with
 * NO reporter (Codex, a plain terminal) keeps skipping: its silence says
 * nothing, and typing into a busy terminal is destructive.</p>
 *
 * <p>A stopped agent is resumed with the prompt, which every provider
 * renders only when the conversation id is bound; without one the resume
 * would be the provider's interactive picker, so an unbound babysitter is
 * skipped rather than woken into a picker.</p>
 */
public final class BabysitWakePolicy {

    public enum Decision {
        /** The agent is idle at its prompt: type the pointer into it. */
        WAKE_VIA_SUBMIT,
        /** The agent is not running and its conversation is bound: resume it with the pointer. */
        WAKE_VIA_RESUME,
        /** A start is in flight, or the agent may be mid-turn or waiting on a permission prompt. */
        SKIP_BUSY,
        /** Not running and no conversation id yet (Codex/Pi bind late): nothing to resume into. */
        SKIP_UNBOUND
    }

    private BabysitWakePolicy() {
    }

    /**
     * @param running            the babysitter has a live process in this IDE
     * @param startingOrClaimed  a start, resume or removal of it is in flight
     * @param activity           its last reported activity; empty when none is reported
     * @param conversationBound  its row carries an agent session id
     * @param reporterExpected   its agent kind ships an activity reporter, so an
     *                           empty activity means the reporter is silent, not
     *                           that the harness never reports
     */
    public static Decision decide(boolean running, boolean startingOrClaimed, Optional<SessionActivity> activity,
                                  boolean conversationBound, boolean reporterExpected) {
        if (startingOrClaimed) {
            return Decision.SKIP_BUSY;
        }
        if (running) {
            boolean silent = (activity.isEmpty() || activity.get() == SessionActivity.UNKNOWN) && reporterExpected;
            return activity.filter(SessionActivity::readyForPrompt).isPresent() || silent
                    ? Decision.WAKE_VIA_SUBMIT
                    : Decision.SKIP_BUSY;
        }
        return conversationBound ? Decision.WAKE_VIA_RESUME : Decision.SKIP_UNBOUND;
    }

    /**
     * Whether {@code prompt} can be a wake pointer on both paths: non-blank,
     * one line, and free of control characters ({@code submitPrompt} refuses
     * a newline, a carriage return and ESC; the rest have no business in a
     * pointer either).
     */
    public static boolean isWakePointer(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return false;
        }
        for (int i = 0; i < prompt.length(); i++) {
            if (Character.isISOControl(prompt.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
