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
     * The inlay's size: the editor's current text width is what it asks
     * for, and the height is the card's whole height at the width it wraps
     * at -- the width the inlay host really gave once there is one.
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
        scheduleSizeCheck();
    }

    /**
     * A text block re-wraps inside the layout pass when the width it was
     * given is not the one it was measured at, and so changes its height
     * there. That invalidation never arrives through {@link #invalidate}:
     * an ancestor that is itself being validated is not valid yet, so the
     * walk up stops below it. Without this check the inlay kept the old
     * height and the card squeezed the block back to the lines that fit --
     * the last line of a comment cut off.
     */
    @Override
    public void doLayout() {
        super.doLayout();
        scheduleSizeCheck();
    }

    private void scheduleSizeCheck() {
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

    /**
     * The inlay host decides the width, not this container: on 263 it gives
     * a component inlay less than the text width it asked for (556 px of a
     * 1031 px request, measured in the unified viewer). A card wrapped for
     * the width asked for was then measured at fewer lines than it was laid
     * out at, and its last line was cut off. So a change of the width
     * really given re-wraps the card and re-measures the inlay.
     */
    @Override
    public void setBounds(int x, int y, int width, int height) {
        boolean widthChanged = width != getWidth();
        super.setBounds(x, y, width, height);
        if (widthChanged) {
            applyWidth();
            scheduleSizeCheck();
        }
    }

    /** The width the card wraps at: the one this container was given, or the text width until it is laid out. */
    private void applyWidth() {
        int given = getWidth();
        int width = (given > 0 ? given : textWidth.getAsInt()) - HORIZONTAL_MARGIN;
        if (width > 0 && card instanceof FindingInlayCard findingCard) {
            findingCard.setWrapWidth(width);
        }
    }
}
