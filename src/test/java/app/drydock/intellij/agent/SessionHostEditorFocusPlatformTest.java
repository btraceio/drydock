package app.drydock.intellij.agent;

import app.drydock.domain.ManagedSessionId;
import app.drydock.intellij.agent.SessionHostModel.Slot;

import com.intellij.openapi.util.Disposer;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import javax.swing.JPanel;

import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.KeyboardFocusManager;
import java.awt.Toolkit;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.beans.PropertyChangeEvent;
import java.util.ArrayList;
import java.util.List;

/**
 * The leased editor's focus-owner watcher: a focus landing inside a mounted
 * pane root is a deliberate pane focus (announced through the controller's
 * focus publisher), a focus leaving the panes departs, a null owner is a
 * window switch and is ignored, and a disposed editor reacts to nothing. Its
 * toolkit click watcher turns a primary click anywhere inside a mounted pane
 * into an announcement that commits no focused slot, and ignores presses,
 * popup triggers, other buttons and clicks outside the panes.
 */
public class SessionHostEditorFocusPlatformTest extends BasePlatformTestCase {

    private final ManagedSessionId a = ManagedSessionId.newId();
    private final ManagedSessionId b = ManagedSessionId.newId();
    private final List<ManagedSessionId> focusEvents = new ArrayList<>();
    private SessionHostController controller;
    private SessionHostEditor editor;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        controller = new SessionHostController(getProject(), new SessionHostState(), id -> { },
                listener -> null, List::of, focusEvents::add);
        Disposer.register(getTestRootDisposable(), controller);
        editor = new SessionHostEditor(getProject(), controller);
        Disposer.register(getTestRootDisposable(), editor);
    }

    public void testAFocusInsideAPaneIsAPaneFocusAndLeavesOnLeaving() {
        controller.show(a);
        editor.refreshLayout();
        SessionPane pane = controller.paneFor(a);

        // show() left the focused slot at PRIMARY; a pane focus announces itself.
        editor.focusOwnerChanged(ownerEvent(pane.root()));
        assertEquals("the focused slot follows the focus", Slot.PRIMARY, controller.layout().focusedSlot());
        assertEquals("the pane focus is announced", List.of(a), focusEvents);

        editor.focusOwnerChanged(ownerEvent(null));
        assertEquals("a null owner preserves the focused slot", Slot.PRIMARY, controller.layout().focusedSlot());
        assertEquals("a null owner does not announce a departure", List.of(a), focusEvents);

        editor.focusOwnerChanged(ownerEvent(pane.focusTarget().orElseGet(pane::root)));
        assertEquals("another component of the same pane is no new focus", List.of(a), focusEvents);

        editor.focusOwnerChanged(ownerEvent(new JPanel()));
        assertEquals("focus outside the panes departs", Slot.NONE, controller.layout().focusedSlot());
        assertEquals("a departure announces nothing", List.of(a), focusEvents);

        editor.focusOwnerChanged(ownerEvent(null));
        assertEquals("a null owner is a window switch, not a departure",
                Slot.NONE, controller.layout().focusedSlot());
        assertEquals(List.of(a), focusEvents);
    }

    public void testAFocusIntoTheHeldPaneAnnouncesThatSession() {
        controller.show(a);
        editor.refreshLayout();
        controller.hold();
        controller.show(b);
        editor.refreshLayout();
        SessionPane held = controller.paneFor(a);

        editor.focusOwnerChanged(ownerEvent(held.root()));
        assertEquals("the held pane took the focus", Slot.HELD, controller.layout().focusedSlot());
        assertEquals(List.of(a), focusEvents);

        SessionPane primary = controller.paneFor(b);
        editor.focusOwnerChanged(ownerEvent(primary.root()));
        assertEquals("back to the primary pane", Slot.PRIMARY, controller.layout().focusedSlot());
        assertEquals(List.of(a, b), focusEvents);
    }

    public void testADisposedEditorReactsToNothing() {
        controller.show(a);
        editor.refreshLayout();
        SessionPane pane = controller.paneFor(a);
        Disposer.dispose(editor);

        editor.focusOwnerChanged(ownerEvent(pane.root()));
        assertEquals("the disposed watcher announces nothing", List.of(), focusEvents);
    }

    public void testAClickOnAChildOfAPaneAnnouncesItThroughTheToolkit() {
        controller.show(a);
        editor.refreshLayout();
        SessionPane pane = controller.paneFor(a);

        // Dispatched to the strip, a child of the root: AWT hands a mouse
        // event to that component alone, so only the toolkit watcher can hear it.
        Component child = pane.strip();
        child.dispatchEvent(click(child, MouseEvent.MOUSE_CLICKED, MouseEvent.BUTTON1, 0, false));
        assertEquals("a click inside the pane announces its session", List.of(a), focusEvents);
    }

    public void testAClickOnTheHeldPaneAnnouncesItWithoutMovingTheFocusedSlot() {
        controller.show(a);
        editor.refreshLayout();
        controller.hold();
        controller.show(b);
        editor.refreshLayout();
        Slot before = controller.layout().focusedSlot();
        var current = controller.layout().current();
        var previous = controller.layout().previous();
        SessionPane held = controller.paneFor(a);

        editor.mouseEvent(click(held.strip(), MouseEvent.MOUSE_CLICKED, MouseEvent.BUTTON1, 0, false));
        assertEquals("the click announces the held session", List.of(a), focusEvents);
        assertEquals("an indication commits no focused slot", before, controller.layout().focusedSlot());
        assertEquals("nor the current session", current, controller.layout().current());
        assertEquals("nor the previous one", previous, controller.layout().previous());
    }

    public void testNonSelectiveMouseEventsAnnounceNothing() {
        controller.show(a);
        editor.refreshLayout();
        SessionPane pane = controller.paneFor(a);
        Component child = pane.strip();

        editor.mouseEvent(click(child, MouseEvent.MOUSE_PRESSED, MouseEvent.BUTTON1, 0, false));
        editor.mouseEvent(click(child, MouseEvent.MOUSE_PRESSED, MouseEvent.BUTTON3, 0, true));
        editor.mouseEvent(click(child, MouseEvent.MOUSE_CLICKED, MouseEvent.BUTTON3, 0, false));
        editor.mouseEvent(click(child, MouseEvent.MOUSE_CLICKED, MouseEvent.BUTTON2, 0, false));
        editor.mouseEvent(click(child, MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1, 0, true));
        editor.mouseEvent(click(new JPanel(), MouseEvent.MOUSE_CLICKED, MouseEvent.BUTTON1, 0, false));
        assertEquals("presses, popup triggers, other buttons and outside clicks announce nothing",
                List.of(), focusEvents);
    }

    public void testADisposedEditorHearsNoClicks() {
        controller.show(a);
        editor.refreshLayout();
        SessionPane pane = controller.paneFor(a);
        int watching = mouseWatchers();
        Disposer.dispose(editor);
        assertEquals("the toolkit watcher leaves with the editor", watching - 1, mouseWatchers());

        editor.mouseEvent(click(pane.strip(), MouseEvent.MOUSE_CLICKED, MouseEvent.BUTTON1, 0, false));
        assertEquals("the disposed watcher announces nothing", List.of(), focusEvents);
    }

    private static int mouseWatchers() {
        return Toolkit.getDefaultToolkit().getAWTEventListeners(AWTEvent.MOUSE_EVENT_MASK).length;
    }

    /** A synthetic mouse event on {@code source} as AWT would deliver it. */
    private static MouseEvent click(Component source, int id, int button, int modifiers, boolean popupTrigger) {
        int buttonMask = switch (button) {
            case MouseEvent.BUTTON1 -> InputEvent.BUTTON1_DOWN_MASK;
            case MouseEvent.BUTTON2 -> InputEvent.BUTTON2_DOWN_MASK;
            default -> InputEvent.BUTTON3_DOWN_MASK;
        };
        int mask = id == MouseEvent.MOUSE_PRESSED ? modifiers | buttonMask : modifiers;
        return new MouseEvent(source, id, System.currentTimeMillis(), mask, 5, 5, 1, popupTrigger, button);
    }

    /** A synthetic focus-owner change as the shared {@link KeyboardFocusManager} would publish it. */
    private static PropertyChangeEvent ownerEvent(Component owner) {
        return new PropertyChangeEvent(KeyboardFocusManager.getCurrentKeyboardFocusManager(),
                "focusOwner", null, owner);
    }
}
