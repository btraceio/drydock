package app.drydock.intellij.review;

import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.util.Objects;
import java.util.function.IntSupplier;

/**
 * The inlay-side container of one review card (a {@link FindingInlayCard} or
 * a {@link ReviewCommentComposer}): it forces the card to the editor's text
 * width — the width a finding's text blocks wrap at — and reserves the card's
 * whole height at that width, so the diff's own scrolling reaches every line
 * of it.
 *
 * <p>The height is never capped. A cap put a scroll pane of its own inside
 * the inlay, and a long finding then showed only its first lines: the wheel
 * over an editor scrolls the editor, not a pane nested in one of its inlays,
 * so the rest could not be reached at all.</p>
 *
 * <p>This mirrors what the platform's own review inlays do (the
 * collaboration tools' {@code EditorComponentInlaysManager} clamps every
 * inlay to the live editor text width and forwards editor resizes to the
 * wrapped component): our insertion path bypasses that manager, so the
 * clamp lives here. The width arrives as a supplier — it changes as the
 * editor is resized — and {@link #editorResized()} is the owner's hook. A
 * card also changes height on its own (a reply arrives, its text re-wraps
 * at the width the layout really gave it): {@link #onSizeChange} tells the
 * owner, which makes the platform re-read the inlay's size.</p>
 *
 * <p>EDT-only, like every component the diff owns.</p>
 */
final class FindingInlayContainer extends JPanel {

    /** The horizontal room the card keeps to itself beyond the text width (breathing room). */
    private static final int HORIZONTAL_MARGIN = 8;

    private final JComponent card;
    private final IntSupplier textWidth;
    /** Told when the preferred size differs from the one last reported; null until the owner sets it. */
    private Runnable sizeChanged;
    private Dimension reported;
    /** At most one size check is pending, however many invalidations a layout pass raises. */
    private boolean checkPending;

    FindingInlayContainer(JComponent card, IntSupplier textWidth) {
        this.card = Objects.requireNonNull(card, "card");
        this.textWidth = Objects.requireNonNull(textWidth, "textWidth");
        setLayout(new BorderLayout());
        setOpaque(false);
        // The card is laid out at exactly the width it was told to wrap at:
        // told one width and given another, it would re-wrap on every layout
        // and be re-told on every measure, each invalidating the other.
        setBorder(BorderFactory.createEmptyBorder(0, 0, 0, HORIZONTAL_MARGIN));
        add(card, BorderLayout.CENTER);
        applyWidth();
    }

    /**
     * Sets the listener told, on the EDT, each time the container's preferred
     * size has changed since it was last told; the size as it is now counts
     * as told.
     */
    void onSizeChange(Runnable listener) {
        sizeChanged = Objects.requireNonNull(listener, "listener");
        reported = getPreferredSize();
    }

    /** The owner's editor-resize hook: re-applies the width and revalidates. EDT. */
    void editorResized() {
        applyWidth();
        revalidate();
    }

    /**
     * The inlay's size: the editor's current text width — what the card's
     * text blocks wrap at, re-applied here so a resize re-wraps before the
     * height is read — and the card's whole height at that width.
     */
    @Override
    public Dimension getPreferredSize() {
        applyWidth();
        int width = textWidth.getAsInt();
        Dimension natural = card.getPreferredSize();
        return width <= 0 ? natural : new Dimension(width, natural.height);
    }

    /**
     * Any change under the card invalidates up to here; whether the size the
     * inlay must reserve changed with it is checked once the pass is over.
     */
    @Override
    public void invalidate() {
        super.invalidate();
        if (sizeChanged == null || checkPending) {
            return; // also JPanel's own constructor, before the fields exist
        }
        checkPending = true;
        EventQueue.invokeLater(() -> {
            checkPending = false;
            Dimension now = getPreferredSize();
            if (!now.equals(reported)) {
                reported = now;
                sizeChanged.run();
            }
        });
    }

    private void applyWidth() {
        int width = textWidth.getAsInt() - HORIZONTAL_MARGIN;
        if (width > 0 && card instanceof FindingInlayCard findingCard) {
            findingCard.setWrapWidth(width);
        }
    }
}
