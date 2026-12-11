package app.drydock.intellij.agent;

import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitState;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryId;
import app.drydock.intellij.tasks.SessionBabysit;

import com.intellij.openapi.actionSystem.ActionPlaces;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tab-command decisions, headless and pure: they are functions of a
 * {@link SessionCommands.State} snapshot and a name, so any drift between
 * the header and the popup starts here, in a table a test can pin.
 * {@link AgentTabCommands#resolve} reads the platform (the catalog index,
 * the data-context walk) and is covered by the platform action tests; what
 * needs pinning here is what each state <em>means</em>. Nothing here is
 * rendered on screen.
 */
class AgentTabCommandsTest {

    private static final String NAME = "Fix the flaky test";

    /** An idle state: nothing in flight, nothing blocking. */
    private static SessionCommands.State idle(boolean running, boolean resumable) {
        return new SessionCommands.State(running, resumable, false, false, false, false, false);
    }

    /** One busy flag set, all others clear. */
    private static SessionCommands.State busy(String flag) {
        return switch (flag) {
            case "starting" -> new SessionCommands.State(false, false, true, false, false, false, false);
            case "stopping" -> new SessionCommands.State(true, false, false, true, false, false, false);
            case "moving" -> new SessionCommands.State(true, false, false, false, true, false, false);
            case "transferring" -> new SessionCommands.State(true, false, false, false, false, true, false);
            default -> throw new IllegalArgumentException(flag);
        };
    }

    /** The state a caller with no editor-derived answer passes: cold, no flags. */
    private static SessionCommands.State cold(boolean hasConversationFallback) {
        return new SessionCommands.State(false,
                SessionCommands.resumable(Optional.empty(), hasConversationFallback),
                false, false, false, false, false);
    }

    @Test
    void onlyTheTwoTabPlacesAreSupported() {
        assertTrue(AgentTabCommands.placeSupported(ActionPlaces.EDITOR_TAB));
        assertTrue(AgentTabCommands.placeSupported(ActionPlaces.EDITOR_TAB_POPUP));
        assertFalse(AgentTabCommands.placeSupported(ActionPlaces.EDITOR_POPUP));
        assertFalse(AgentTabCommands.placeSupported(ActionPlaces.ACTION_SEARCH));
        assertFalse(AgentTabCommands.placeSupported(""));
        assertTrue(AgentTabCommands.isPopup(ActionPlaces.EDITOR_TAB_POPUP));
        assertFalse(AgentTabCommands.isPopup(ActionPlaces.EDITOR_TAB));
    }

    @Test
    void everyBusyFlagDisablesEveryCommandAndNamesItself() {
        for (String flag : new String[]{"starting", "stopping", "moving", "transferring"}) {
            SessionCommands.State state = busy(flag);
            AgentTabCommands.Shown own =
                    AgentTabCommands.ownProject(true, state, NAME, true);
            assertFalse(own.enabled(), flag + " must disable own-project");
            assertTrue(own.visible(), "a hosted session keeps its own-project command visible");
            AgentTabCommands.Shown lifecycle = AgentTabCommands.lifecycle(state, NAME, true);
            assertFalse(lifecycle.enabled(), flag + " must disable the lifecycle command");
            assertEquals(SessionCommands.busyLabel(state).orElseThrow(), lifecycle.text(),
                    flag + " must say what is in flight rather than the command it refuses");
            assertEquals(SessionCommands.busyLabel(state).orElseThrow(), lifecycle.tooltip());
            AgentTabCommands.Shown done = AgentTabCommands.done(state, NAME, true);
            assertFalse(done.enabled(), flag + " must disable Done");
            assertTrue(done.visible());
            if ("moving".equals(flag)) {
                // The strip's Changes link is gated by a move and a gone
                // checkout only (AgentConsoleStrip) — it stays clickable
                // while a stop or a transfer is in flight, and so does the
                // popup.
                assertFalse(AgentTabCommands.changes(Optional.of(false), false, state, NAME, true)
                                .enabled(),
                        flag + " must disable Changes");
            }
        }
    }

    @Test
    void anIdleSessionEnablesEverythingApplicable() {
        SessionCommands.State state = idle(true, false);
        assertTrue(AgentTabCommands.ownProject(true, state, NAME, true).enabled());
        assertTrue(AgentTabCommands.ownProject(true, state, NAME, false).enabled());
        assertTrue(AgentTabCommands.lifecycle(state, NAME, false).enabled());
        assertTrue(AgentTabCommands.done(state, NAME, false).enabled());
        assertTrue(AgentTabCommands.changes(Optional.of(false), false, state, NAME, true).enabled());
        assertTrue(AgentTabCommands.transfer(true, state, NAME, true).enabled());
        assertTrue(AgentTabCommands.rename(state, NAME, true).enabled());
    }

    @Test
    void tooltipsNameTheSession() {
        assertEquals("Open " + NAME + " in its own project window",
                AgentTabCommands.ownProject(true, idle(true, false), NAME, true).tooltip());
        assertEquals("Deactivate " + NAME,
                AgentTabCommands.lifecycle(idle(true, false), NAME, true).tooltip());
        assertEquals("Resume " + NAME,
                AgentTabCommands.lifecycle(idle(false, true), NAME, true).tooltip());
        assertEquals("Start " + NAME,
                AgentTabCommands.lifecycle(idle(false, false), NAME, true).tooltip());
        assertEquals("Show " + NAME + "'s changes",
                AgentTabCommands.changes(Optional.of(false), false, idle(true, false), NAME, true).tooltip());
        assertEquals("Show " + NAME + "'s changes in its own project window",
                AgentTabCommands.changes(Optional.of(false), true, idle(true, false), NAME, true).tooltip());
        assertEquals("Done with " + NAME + "…",
                AgentTabCommands.done(idle(true, false), NAME, true).tooltip());
    }

    @Test
    void aColdSessionLabelsThroughTheStripFallback() {
        assertEquals("Resume", AgentTabCommands.lifecycle(cold(true), NAME, false).text());
        assertEquals("Resume " + NAME, AgentTabCommands.lifecycle(cold(true), NAME, false).tooltip());
        assertEquals("Start", AgentTabCommands.lifecycle(cold(false), NAME, false).text());
        assertEquals("Start " + NAME, AgentTabCommands.lifecycle(cold(false), NAME, false).tooltip());
    }

    @Test
    void aWindowDetachedLiveExecutionIsShownNotDeactivatedOrStarted() {
        // A6, reconnect first: the tab is open here but the execution runs
        // elsewhere or without a window, so the primary offers Show agent
        // in BOTH surfaces — never Deactivate from a detached view, never a
        // start — even when a conversation exists to resume into: the agent
        // runs, the question is showing it.
        for (boolean popup : new boolean[]{false, true}) {
            SessionCommands.State detached = new SessionCommands.State(true, true,
                    false, false, false, false, false, true);
            AgentTabCommands.Shown shown = AgentTabCommands.lifecycle(detached, NAME, popup);
            assertTrue(shown.visible());
            assertTrue(shown.enabled(), "a detached live agent can always be shown");
            assertEquals("Show agent", shown.text());
            assertEquals("Show agent " + NAME, shown.tooltip());
            assertEquals(SessionCommands.Lifecycle.SHOW_AGENT.icon(), shown.icon());
        }
        // The busy rule still wins over Show agent: the session belongs to
        // the in-flight operation, wherever it runs.
        SessionCommands.State moving = new SessionCommands.State(true, false,
                false, false, true, false, false, true);
        AgentTabCommands.Shown busy = AgentTabCommands.lifecycle(moving, NAME, true);
        assertFalse(busy.enabled(), "a move in flight must disable the lifecycle");
        assertEquals("Opening project window…", busy.text());
    }

    @Test
    void changesKeepsTheStripSemantics() {
        SessionCommands.State stopped = idle(false, true);
        assertTrue(AgentTabCommands.changes(Optional.of(false), false, stopped, NAME, true).enabled(),
                "a stopped session keeps Changes: it is the way back to a closed review workbench");
        SessionCommands.State running = idle(true, false);
        assertFalse(AgentTabCommands.changes(Optional.empty(), false, running, NAME, true).visible(),
                "an unknown checkout fact hides Changes rather than offering a blind click");
        AgentTabCommands.Shown healthy =
                AgentTabCommands.changes(Optional.of(false), false, running, NAME, true);
        assertTrue(healthy.visible());
        assertTrue(healthy.enabled());
        assertEquals("Show Changes", healthy.text());
        AgentTabCommands.Shown gone =
                AgentTabCommands.changes(Optional.of(true), false, running, NAME, true);
        assertTrue(gone.visible());
        assertFalse(gone.enabled(), "a gone checkout disables Changes");
        SessionCommands.State moving = busy("moving");
        assertFalse(AgentTabCommands.changes(Optional.of(false), false, moving, NAME, true).enabled(),
                "a move in flight disables Changes");
        AgentTabCommands.Shown hosted =
                AgentTabCommands.changes(Optional.of(false), true, running, NAME, true);
        assertEquals("Show Changes in Own Project Window", hosted.text());
        assertEquals(SessionCommands.Command.CHANGES.icon(), hosted.icon());
    }

    @Test
    void thePopupOnlyCommandsHideInTheHeader() {
        SessionCommands.State state = idle(true, false);
        assertFalse(AgentTabCommands.changes(Optional.of(false), false, state, NAME, false).visible());
        assertFalse(AgentTabCommands.transfer(true, state, NAME, false).visible());
        assertFalse(AgentTabCommands.rename(state, NAME, false).visible());
        assertTrue(AgentTabCommands.ownProject(true, state, NAME, false).visible(),
                "the header carries the own-project shortcut");
        assertTrue(AgentTabCommands.lifecycle(state, NAME, false).visible(),
                "the header carries the lifecycle shortcut");
        assertTrue(AgentTabCommands.done(state, NAME, false).visible(),
                "the header carries the Done shortcut");
    }

    @Test
    void ownProjectAppearsOnlyWhenHosted() {
        SessionCommands.State state = idle(true, false);
        assertFalse(AgentTabCommands.ownProject(false, state, NAME, true).visible(),
                "already in the owning project: nothing to jump to");
        AgentTabCommands.Shown popup = AgentTabCommands.ownProject(true, state, NAME, true);
        assertEquals("Open in Own Project Window", popup.text());
        AgentTabCommands.Shown header = AgentTabCommands.ownProject(true, state, NAME, false);
        assertEquals(SessionCommands.Command.OWN_PROJECT.label(), header.text());
        assertEquals(SessionCommands.Command.OWN_PROJECT.icon(), popup.icon());
    }

    @Test
    void mainProjectIsThePopupsInverseOwnProjectJump() {
        assertFalse(AgentTabCommands.mainProject(Optional.empty(), idle(true, false), NAME, true).visible(),
                "no registered main checkout: nothing to raise");
        assertFalse(AgentTabCommands.mainProject(Optional.of(false), idle(true, false), NAME, true).visible(),
                "this window is the main checkout: nothing to open");
        assertFalse(AgentTabCommands.mainProject(Optional.of(true), idle(true, false), NAME, false).visible(),
                "the header keeps its three shortcuts: popup only");
        AgentTabCommands.Shown popup = AgentTabCommands.mainProject(Optional.of(true), idle(true, false), NAME, true);
        assertTrue(popup.visible());
        assertTrue(popup.enabled());
        assertEquals("Open Main Project Window", popup.text());
        assertEquals("Open " + NAME + "'s repository in its main project window", popup.tooltip());
        assertEquals(SessionCommands.Command.MAIN_PROJECT.icon(), popup.icon());
        assertFalse(AgentTabCommands.mainProject(Optional.of(true), busy("moving"), NAME, true).enabled(),
                "a move in flight disables the jump");
    }

    @Test
    void transferKeepsTheStripRules() {
        SessionCommands.State running = idle(true, false);
        assertTrue(AgentTabCommands.transfer(true, running, NAME, true).visible());
        assertEquals("Transfer to Another Agent…", AgentTabCommands.transfer(true, running, NAME, true).text());
        assertEquals(SessionCommands.Command.TRANSFER.icon(), AgentTabCommands.transfer(true, running, NAME, true).icon());
        assertFalse(AgentTabCommands.transfer(false, running, NAME, true).visible(),
                "no transfer available: nothing to offer");
        assertFalse(AgentTabCommands.transfer(true, idle(false, true), NAME, true).visible(),
                "a stopped session has no live agent to transfer");
        assertFalse(AgentTabCommands.transfer(true, busy("transferring"), NAME, true).visible(),
                "a transfer in flight is not offered again");
        assertFalse(AgentTabCommands.transfer(true, busy("moving"), NAME, true).enabled(),
                "a move in flight disables Transfer");
    }

    @Test
    void renameAndDoneSayWhatTheyDo() {
        AgentTabCommands.Shown rename = AgentTabCommands.rename(idle(true, false), NAME, true);
        assertTrue(rename.visible());
        assertTrue(rename.enabled());
        assertEquals("Rename Session…", rename.text());
        assertNull(rename.icon(), "Rename has no agreed icon; the popup shows text only");
        AgentTabCommands.Shown done = AgentTabCommands.done(idle(true, false), NAME, false);
        assertEquals("Done…", done.text());
        assertEquals("Done with This Session…", AgentTabCommands.done(idle(true, false), NAME, true).text(),
                "among a tab's stock entries the popup label names its object");
        assertEquals(SessionCommands.Command.DONE.icon(), done.icon());
    }

    // ---- id-keyed facts: precedence of controller facts over the legacy editor fact ----

    private static final ManagedSessionId ID = ManagedSessionId.newId();

    private static SessionPaneFacts known(boolean resumable, boolean checkoutGone) {
        return new SessionPaneFacts(SessionPaneFacts.State.KNOWN, "", Optional.empty(), resumable,
                Optional.empty(), false, checkoutGone);
    }

    private static Function<ManagedSessionId, Optional<SessionPaneFacts>> answering(SessionPaneFacts facts) {
        return id -> id.equals(ID) ? Optional.of(facts) : Optional.empty();
    }

    private static final Function<ManagedSessionId, Optional<SessionPaneFacts>> NOTHING = id -> Optional.empty();

    @Test
    void aResolvedIdFactIsTheAnswer() {
        assertEquals(Optional.of(true), AgentTabCommands.knownResumable(answering(known(true, false)), ID));
        assertEquals(Optional.of(false), AgentTabCommands.knownCheckoutGone(answering(known(true, false)), ID));
    }

    @Test
    void anUnresolvedIdAnswerSaysNothing() {
        SessionPaneFacts loading = new SessionPaneFacts(SessionPaneFacts.State.LOADING, "", Optional.empty(),
                false, Optional.empty(), false, false);
        assertEquals(Optional.empty(), AgentTabCommands.knownResumable(answering(loading), ID));
    }

    @Test
    void aMissingIdFactIsNoFact() {
        assertEquals(Optional.empty(), AgentTabCommands.knownResumable(NOTHING, ID));
        assertEquals(Optional.empty(), AgentTabCommands.knownCheckoutGone(NOTHING, ID));
    }

    // ---- canonical host file: the project's last focused attached pane ----

    private static SessionHostController.Layout layout(ManagedSessionId primary, ManagedSessionId held,
                                                       ManagedSessionId current) {
        return new SessionHostController.Layout(Optional.ofNullable(primary), Optional.ofNullable(held),
                Optional.ofNullable(current), Optional.empty(), SessionHostModel.Slot.NONE);
    }

    @Test
    void theCanonicalTargetIsTheCurrentSessionOfAnAttachedPrimaryOrHeldPane() {
        ManagedSessionId other = ManagedSessionId.newId();
        assertEquals(Optional.of(ID),
                AgentTabCommands.lastFocusedAttached(layout(ID, null, ID), true));
        assertEquals(Optional.of(ID), AgentTabCommands.lastFocusedAttached(layout(other, ID, ID), true),
                "a held pane the user focused last is the target, not the primary");
    }

    @Test
    void anUnattachedHostHasNoCanonicalTarget() {
        assertEquals(Optional.empty(), AgentTabCommands.lastFocusedAttached(layout(ID, null, ID), false));
    }

    @Test
    void aCurrentSessionThatLeftBothSlotsIsNoTargetAndNothingIsSubstituted() {
        ManagedSessionId other = ManagedSessionId.newId();
        assertEquals(Optional.empty(), AgentTabCommands.lastFocusedAttached(layout(other, null, ID), true));
        assertEquals(Optional.empty(), AgentTabCommands.lastFocusedAttached(layout(null, null, ID), true));
    }

    /**
     * Seen in the IDE: a freshly opened window restores its remembered
     * session into the primary slot without activating it, and the tab's
     * popup then had no Start, Rename, Done or Changes for the one pane it
     * showed.
     */
    @Test
    void aHostWithNothingActivatedTargetsTheOnePaneItShows() {
        ManagedSessionId other = ManagedSessionId.newId();
        assertEquals(Optional.of(ID), AgentTabCommands.lastFocusedAttached(layout(ID, null, null), true),
                "the restored primary is the only pane on the tab");
        assertEquals(Optional.of(ID), AgentTabCommands.lastFocusedAttached(layout(null, ID, null), true),
                "held without being activated, it is still the only pane on the tab");
        assertEquals(Optional.empty(), AgentTabCommands.lastFocusedAttached(layout(ID, other, null), true),
                "two panes and nothing activated: nothing says which was meant");
        assertEquals(Optional.empty(), AgentTabCommands.lastFocusedAttached(layout(null, null, null), true));
        assertEquals(Optional.empty(), AgentTabCommands.lastFocusedAttached(layout(ID, null, null), false),
                "and never for a host that is not attached");
    }

    @Test
    void eachProjectResolvesFromItsOwnLayoutOnly() {
        ManagedSessionId foreignSession = ManagedSessionId.newId();
        SessionHostController.Layout own = layout(ID, null, ID);
        SessionHostController.Layout foreign = layout(foreignSession, null, foreignSession);
        assertEquals(Optional.of(ID), AgentTabCommands.lastFocusedAttached(own, true));
        assertEquals(Optional.of(foreignSession), AgentTabCommands.lastFocusedAttached(foreign, true));
        assertEquals(Optional.empty(), AgentTabCommands.lastFocusedAttached(layout(null, null, null), true),
                "a foreign project's idle host does not borrow this one's pane");
    }

    @Test
    void theBabysittingJumpIsPopupOnlyAndNamesTheOtherSide() {
        BabysitPairing pairing = new BabysitPairing(ManagedSessionId.newId(), ManagedSessionId.newId(),
                RepositoryId.newId(), 12, BabysitState.WATCHING);
        Optional<SessionBabysit> babysitter = Optional.of(
                new SessionBabysit(SessionBabysit.Role.BABYSITTER, pairing, Optional.empty()));
        Optional<SessionBabysit> watched = Optional.of(
                new SessionBabysit(SessionBabysit.Role.WATCHED, pairing, Optional.empty()));

        assertFalse(AgentTabCommands.babysit(Optional.empty(), NAME, true).visible(), "no engagement, no jump");
        assertFalse(AgentTabCommands.babysit(babysitter, NAME, false).visible(), "never a header icon");
        AgentTabCommands.Shown toWatched = AgentTabCommands.babysit(babysitter, NAME, true);
        assertTrue(toWatched.visible() && toWatched.enabled());
        assertEquals("Go to Watched Session", toWatched.text());
        AgentTabCommands.Shown toBabysitter = AgentTabCommands.babysit(watched, NAME, true);
        assertEquals("Go to Babysitter", toBabysitter.text());
        assertEquals("Switch to the babysitter of " + NAME + "'s PR #12", toBabysitter.tooltip());
        SessionBabysit stopped = new SessionBabysit(SessionBabysit.Role.BABYSITTER,
                pairing.withState(BabysitState.STOPPED), Optional.empty());
        assertTrue(AgentTabCommands.babysit(Optional.of(stopped), NAME, true).visible(),
                "a stopped babysitter keeps its way back to the session it watched");
    }
}
