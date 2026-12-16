package app.drydock.intellij.review;

import app.drydock.review.ReviewAnnotation;

import com.intellij.collaboration.ui.codereview.editor.EditorComponentInlaysUtilKt;
import com.intellij.diff.FrameDiffTool;
import com.intellij.diff.requests.ContentDiffRequest;
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer;
import com.intellij.diff.tools.util.base.DiffViewerBase;
import com.intellij.diff.tools.util.base.DiffViewerListener;
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer;
import com.intellij.diff.util.Side;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.Inlay;
import com.intellij.openapi.editor.colors.EditorFontType;
import com.intellij.openapi.editor.ex.EditorEx;
import com.intellij.openapi.editor.markup.GutterIconRenderer;
import com.intellij.openapi.editor.markup.HighlighterLayer;
import com.intellij.openapi.editor.markup.HighlighterTargetArea;
import com.intellij.openapi.editor.markup.RangeHighlighter;
import com.intellij.openapi.editor.markup.TextAttributes;
import com.intellij.util.ui.JBUI;

import java.awt.EventQueue;
import java.awt.FontMetrics;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import javax.swing.Icon;
import javax.swing.JComponent;
import kotlin.jvm.functions.Function1;

/**
 * The decoration layer of a hunk diff (spec "Review surface and diff
 * inlays", AC1/AC6/AC7). {@link #viewerChanged} — the processor listener's
 * dispatch point — converts the active viewer through the injected
 * {@link ViewerHosts} seam, attaches a viewer-owned after-rediff listener,
 * and decorates only that viewer's editors, immediately when no rediff is
 * pending. Placement is {@link ReviewFindingPlacement}'s decision: exact
 * side ({@code n<N>} RIGHT, {@code o<N>} LEFT), or the file's first-hunk
 * fallback with the drift hint; {@code UnifiedDiffViewer} side lines are
 * converted with {@code transferLineToOneside}. Component inlays go through
 * the Java-callable {@code EditorComponentInlaysUtilKt.insertComponentAfter}
 * with a non-null renderer factory (263 rejects null — cairn
 * {@code intellij-findings-triage/2026-10-24-platform-inlay-gutter-api-263});
 * the severity gutter mark is a {@link RangeHighlighter}, removed through
 * the markup model because a highlighter is not a {@code Disposable} on 263.
 * Every rebuild releases the previous cards, inlays and highlighters
 * explicitly — each {@link FindingInlayCard} is disposed with its release so
 * a late completion on a detached card changes nothing, and each handle in
 * isolation so one failing release is logged and never strands the rest;
 * store-driven rebuild bursts coalesce into one pending rebuild; cards are
 * built for every unresolved finding of the decorated file, including
 * CONFIRMED/DISMISSED (Undo, or the reviewer's own comment's links, stay
 * reachable). No timers; listeners are owned
 * by the viewer they watch.
 */
public final class ReviewDiffInlays {

    /** One diff's decorations: path, current row keys, first-hunk fallback target, and findings. */
    public record Decorations(
            String path,
            Set<String> rowKeys,
            ReviewDiffRequests.ScrollTarget firstHunkFallback,
            List<ReviewAnnotation> findings
    ) {
        public Decorations {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(firstHunkFallback, "firstHunkFallback");
            rowKeys = Set.copyOf(Objects.requireNonNull(rowKeys, "rowKeys"));
            findings = List.copyOf(Objects.requireNonNull(findings, "findings"));
        }
    }

    /**
     * Everything the layer needs from the active diff viewer (fakes pin it
     * in tests). {@link #oneSideLine} answers the oneside (unified) line
     * for a two-side {@code (side, line)} anchor — two-side viewers answer
     * the line unchanged — and negative means unmappable: render nothing.
     */
    public interface ViewerHost {
        Optional<String> requestPath();

        /** The editor a placement on {@code side} decorates; null when the viewer has none. */
        EditorHost editorOn(Side side);

        int oneSideLine(Side side, int line);

        boolean rediffPending();

        /** Registers the viewer-owned after-rediff callback. */
        void onAfterRediff(Runnable decorate);

        /**
         * The request no longer shows the reviewed text
         * ({@link ReviewDiffContents.Staleness}): line keys no longer address
         * its lines, so nothing keyed by them is drawn.
         */
        default boolean stale() {
            return false;
        }

        /** Registers a callback for the moment the request turns {@link #stale()}; any thread. */
        default void onStale(Runnable callback) {
        }
    }

    /** Converts the platform's active viewer into a {@link ViewerHost}; null means "not decoratable". */
    public interface ViewerHosts {
        ViewerHost host(FrameDiffTool.DiffViewer viewer);
    }

    /** One editor the layer decorates; the production adapter wraps an {@link EditorEx}. */
    public interface EditorHost {
        int lineCount();

        /** Inserts the card component after {@code line}; the handle releases the inlay. */
        Owned insertCardAfter(int line, JComponent card);

        /** Adds the severity gutter mark at {@code line}; the handle removes the highlighter. */
        Owned addGutterMark(int line, ReviewAnnotation finding);

        /**
         * Marks the finding's lines {@code startLine..endLine} (inclusive) with
         * a range highlighter whose error-stripe mark shows on the scrollbar
         * ruler in the severity's colour; the handle removes it. An editor
         * that cannot draw ranges draws none.
         */
        default Owned addFindingRange(int startLine, int endLine, ReviewAnnotation finding) {
            return () -> { };
        }
    }

    /** One decoration the layer owns: release() removes it (inlay dispose / highlighter removal). */
    public interface Owned {
        void release();
    }

    /** Builds one card per finding ({@link #triageCards} is the production one). */
    public interface CardFactory {
        JComponent card(ReviewAnnotation finding, Optional<String> driftHint);
    }

    /** The write side behind a card's buttons; each call carries the card so its owner clears progress. */
    public interface CardActions {
        void confirm(ReviewAnnotation.Key key, FindingInlayCard card);

        void dismiss(ReviewAnnotation.Key key, FindingInlayCard card);

        void undo(ReviewAnnotation.Key key, FindingInlayCard card);

        void comment(ReviewAnnotation.Key key, FindingInlayCard card, String text);

        /** Confirm Fix: confirmed for the session, never for the pull request. */
        void requestFix(ReviewAnnotation.Key key, FindingInlayCard card);

        /** Challenge: {@code text} is appended to the thread and the session is asked to answer it. */
        void challenge(ReviewAnnotation.Key key, FindingInlayCard card, String text);

        /** Post to PR (the reviewer's own comment): confirmed for the pull request, whatever its lane. */
        void requestPost(ReviewAnnotation.Key key, FindingInlayCard card);

        /** Delete (the reviewer's own comment): removed from the store. */
        void delete(ReviewAnnotation.Key key, FindingInlayCard card);
    }

    /**
     * An open comment composer: the file it comments on, the line key its
     * range ends on ({@code n12}, {@code o10}) — the composer sits under that
     * line — and its component.
     */
    public record Composer(String path, String endKey, JComponent component) {
        public Composer {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(endKey, "endKey");
            Objects.requireNonNull(component, "component");
        }
    }

    /** The EDT queue the layer hops through; production is the application's invokeLater. */
    public interface EdtQueue {
        void invokeLater(Runnable runnable);
    }

    /**
     * 263 rejects a null renderer factory before creating the inlay; this is
     * the platform default's own factory — no gutter icon on the inlay
     * itself, the severity mark comes from the range highlighter.
     */
    private static final Function1<Inlay<?>, GutterIconRenderer> NO_GUTTER_RENDERER = inlay -> null;

    /** An unexpected release failure is logged here, never silently swallowed. */
    private static final Logger LOG = System.getLogger(ReviewDiffInlays.class.getName());

    private final EdtQueue edt;
    private final ViewerHosts hosts;
    private final CardFactory cards;

    private ViewerHost viewer;
    /** The platform viewer behind {@link #viewer}, to answer {@link #shows}. */
    private FrameDiffTool.DiffViewer shownViewer;
    /**
     * The open composer and its inlay. They outlive the finding rebuilds: a
     * store change must not take the box a reviewer is typing in, so only a
     * new viewer, a close or the layer's disposal releases the inlay.
     */
    private Composer composer;
    private Owned composerInlay;
    private Decorations decorations;

    /** The decorations the layer currently shows; null before the first application. EDT. */
    public Decorations decorations() {
        return decorations;
    }
    /** What the layer has drawn, in the order of the decorations' findings. */
    private final List<Drawn> drawn = new ArrayList<>();
    private boolean rebuildPending;
    private boolean disposed;

    /** The production layer: platform hosts and the application's EDT queue. */
    public ReviewDiffInlays(EdtQueue edt, CardFactory cards) {
        this(edt, ReviewDiffInlays::hostFor, cards);
    }

    /** The testable layer: hosts and EDT queue are injected seams. */
    ReviewDiffInlays(EdtQueue edt, ViewerHosts hosts, CardFactory cards) {
        this.edt = Objects.requireNonNull(edt, "edt");
        this.hosts = Objects.requireNonNull(hosts, "hosts");
        this.cards = Objects.requireNonNull(cards, "cards");
    }

    /** The production EDT queue. */
    public static EdtQueue platformEdt() {
        return runnable -> ApplicationManager.getApplication().invokeLater(runnable);
    }

    /** The production card factory: a {@link FindingInlayCard} per finding, invoking {@code actions}. */
    public static CardFactory triageCards(Clock clock, CardActions actions) {
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(actions, "actions");
        return (finding, driftHint) -> {
            ReviewAnnotation.Key key = finding.key();
            FindingInlayCard[] card = new FindingInlayCard[1];
            FindingInlayCard.Callbacks callbacks = new FindingInlayCard.Callbacks() {
                @Override public void confirmPost() { actions.confirm(key, card[0]); }
                @Override public void confirmFix() { actions.requestFix(key, card[0]); }
                @Override public void post() { actions.requestPost(key, card[0]); }
                @Override public void dismiss() { actions.dismiss(key, card[0]); }
                @Override public void delete() { actions.delete(key, card[0]); }
                @Override public void undo() { actions.undo(key, card[0]); }
                @Override public void comment(String text) { actions.comment(key, card[0], text); }
                @Override public void challenge(String text) { actions.challenge(key, card[0], text); }
            };
            card[0] = new FindingInlayCard(finding, driftHint, clock, callbacks);
            return card[0];
        };
    }

    /**
     * The processor listener's dispatch point. Hops to the EDT when the
     * platform callback arrives elsewhere, then re-targets decoration to
     * the viewer — releasing the previous viewer's marks explicitly,
     * attaching the viewer-owned after-rediff listener, and decorating
     * immediately when no rediff is pending.
     */
    public void viewerChanged(FrameDiffTool.DiffViewer viewer) {
        if (!EventQueue.isDispatchThread()) {
            edt.invokeLater(() -> viewerChanged(viewer));
            return;
        }
        ViewerHost host = hosts.host(viewer);
        releaseDecorations();
        releaseComposerInlay(); // it sat in the previous viewer's editor
        if (disposed) {
            return;
        }
        this.viewer = host;
        this.shownViewer = host == null ? null : viewer;
        if (host == null) {
            return; // no editor lines to address (binary, unknown viewer)
        }
        // A request turns stale on the viewer's rediff thread; the rebuild
        // that follows on the EDT then finds it stale and draws nothing.
        host.onStale(() -> edt.invokeLater(this::rebuildRequested));
        if (host.rediffPending()) {
            host.onAfterRediff(() -> {
                decorateNow();
                placeComposer();
            });
        } else {
            decorateNow();
            placeComposer();
        }
    }

    /** Whether {@code candidate} is the viewer this layer decorates now. EDT. */
    public boolean shows(FrameDiffTool.DiffViewer candidate) {
        requireEdt();
        return candidate != null && candidate == shownViewer;
    }

    /**
     * Opens {@code next} under the line its range ends on, replacing any
     * open composer. It stays through finding rebuilds and follows a viewer
     * switch (unified to side by side); nothing is drawn while the viewer
     * shows another file or stale text. EDT.
     */
    public void openComposer(Composer next) {
        requireEdt();
        if (disposed) {
            return;
        }
        releaseComposerInlay();
        composer = Objects.requireNonNull(next, "next");
        placeComposer();
    }

    /** Closes the open composer, if any. EDT. */
    public void closeComposer() {
        requireEdt();
        composer = null;
        releaseComposerInlay();
    }

    /** The open composer, if any. */
    public Optional<Composer> composer() {
        return Optional.ofNullable(composer);
    }

    /** Places the open composer in the live viewer, unless it already sits there. */
    private void placeComposer() {
        if (!EventQueue.isDispatchThread()) {
            edt.invokeLater(this::placeComposer);
            return;
        }
        Composer open = composer;
        ViewerHost host = viewer;
        if (disposed || open == null || host == null || composerInlay != null || host.stale()
                || !host.requestPath().map(open.path()::equals).orElse(false)) {
            return;
        }
        ReviewDiffRequests.ScrollTarget target;
        try {
            target = ReviewDiffRequests.scrollTarget(open.endKey());
        } catch (IllegalArgumentException e) {
            return; // not a line key: no line to sit under
        }
        int line = host.oneSideLine(target.side(), target.line());
        EditorHost editor = host.editorOn(target.side());
        if (editor == null || line < 0 || line >= editor.lineCount()) {
            return;
        }
        composerInlay = editor.insertCardAfter(line, open.component());
    }

    private void releaseComposerInlay() {
        Owned inlay = composerInlay;
        composerInlay = null;
        if (inlay != null) {
            try {
                inlay.release();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Releasing the review comment composer failed", e);
            }
        }
    }

    /** Replaces the decorations and schedules a coalesced rebuild of the live viewer. */
    public void setDecorations(Decorations next) {
        requireEdt();
        if (disposed) {
            return;
        }
        decorations = Objects.requireNonNull(next, "next");
        scheduleRebuild();
    }

    /** A store change arrived: redraw what changed in the current decorations, coalesced. */
    public void rebuildRequested() {
        requireEdt();
        if (disposed) {
            return;
        }
        scheduleRebuild();
    }

    /** Releases every card, inlay and highlighter the layer owns; nothing survives disposal. */
    public void dispose() {
        requireEdt(); // releases Swing-owned decorations: an off-EDT dispose would race the EDT mutations
        disposed = true;
        releaseDecorations();
        releaseComposerInlay();
        composer = null;
        decorations = null;
        viewer = null;
        shownViewer = null;
    }

    // ---- the rebuild --------------------------------------------------------

    private void scheduleRebuild() {
        if (rebuildPending) {
            return; // one pending rebuild absorbs the burst
        }
        rebuildPending = true;
        edt.invokeLater(() -> {
            rebuildPending = false;
            decorate(true);
        });
    }

    /** The viewer's text is new (another viewer, a rediff): nothing drawn before is kept. */
    private void decorateNow() {
        decorate(false);
    }

    /**
     * Draws the current decorations. With {@code keep}, a finding that is
     * drawn already, unchanged and on the same line, keeps its card and
     * inlay: releasing every inlay and inserting it again collapses the
     * editor's height and grows it back as the new cards are measured,
     * which moved the diff away from the card the reviewer had just
     * clicked. A card is drawn anew when its finding changed, and so is
     * every later card of the same line, so the cards under one line stay
     * in the findings' order.
     */
    private void decorate(boolean keep) {
        if (!EventQueue.isDispatchThread()) {
            edt.invokeLater(() -> decorate(keep));
            return;
        }
        Decorations current = decorations;
        ViewerHost host = viewer;
        if (disposed || !keep || host == null || current == null
                // the viewer shows another file's request: never paint A's findings on B's diff
                || !host.requestPath().map(current.path()::equals).orElse(false)
                // the file was edited after the review: its line keys point at other lines now
                || host.stale()) {
            releaseDecorations();
        }
        if (disposed || host == null || current == null
                || !host.requestPath().map(current.path()::equals).orElse(false) || host.stale()) {
            return;
        }
        Map<ReviewAnnotation.Key, Drawn> before = new HashMap<>();
        for (Drawn old : drawn) {
            before.put(old.finding().key(), old);
        }
        record Wanted(ReviewAnnotation finding, ReviewFindingPlacement.Placement placement, int line, Drawn kept) { }
        List<Wanted> wanted = new ArrayList<>();
        Set<String> redrawn = new HashSet<>(); // "side:line" slots where a card changed
        for (ReviewAnnotation finding : current.findings()) {
            if (finding.resolved() || !finding.file().equals(current.path())) {
                continue; // every unresolved finding of this file, any triage (its card's links stay reachable)
            }
            ReviewFindingPlacement.Placement placement = ReviewFindingPlacement.placement(
                    finding.startKey(), current.rowKeys(), current.firstHunkFallback());
            int line = host.oneSideLine(placement.side(), placement.line());
            String slot = placement.side() + ":" + line;
            Drawn old = before.get(finding.key());
            boolean same = old != null && !redrawn.contains(slot) && old.side() == placement.side()
                    && old.line() == line && old.finding().equals(finding)
                    && old.driftHint().equals(placement.driftHint());
            if (same) {
                before.remove(finding.key());
            } else {
                redrawn.add(slot);
            }
            wanted.add(new Wanted(finding, placement, line, same ? old : null));
        }
        drawn.clear();
        for (Wanted want : wanted) {
            if (want.kept() != null) {
                drawn.add(want.kept());
                continue;
            }
            ReviewAnnotation finding = want.finding();
            int line = want.line();
            EditorHost editor = host.editorOn(want.placement().side());
            if (editor == null || line < 0 || line >= editor.lineCount()) {
                continue; // no editor line to address; never a wrong-line guess
            }
            JComponent card = cards.card(finding, want.placement().driftHint());
            Owned inlay = editor.insertCardAfter(line, card);
            List<Owned> marks = new ArrayList<>();
            marks.add(editor.addGutterMark(line, finding));
            ReviewFindingPlacement.range(finding.startKey(), finding.endKey(), current.rowKeys())
                    .ifPresent(range -> {
                        int start = host.oneSideLine(range.side(), range.startLine());
                        int end = host.oneSideLine(range.side(), range.endLine());
                        if (start >= 0 && end >= start && end < editor.lineCount()) {
                            marks.add(editor.addFindingRange(start, end, finding));
                        }
                    });
            drawn.add(new Drawn(finding, want.placement().driftHint(), want.placement().side(), line,
                    card, inlay, marks));
        }
        // The changed, moved or gone, released only now that their successors are in: taking a
        // card out first shortens the editor, and one scrolled to its end slides down for good.
        release(List.copyOf(before.values()));
    }

    /** One finding as drawn: its card, the inlay holding it and its highlighters, at {@code line} of a side's editor. */
    private record Drawn(ReviewAnnotation finding, Optional<String> driftHint, Side side, int line,
                         JComponent card, Owned inlay, List<Owned> marks) { }

    /**
     * Explicit removal: every prior card disposed, every prior inlay
     * disposed, every prior highlighter removed — each handle in isolation,
     * so one failing release is logged and never strands the rest, and the
     * lists end up empty whatever happened.
     */
    private void releaseDecorations() {
        List<Drawn> all = List.copyOf(drawn);
        drawn.clear();
        release(all);
    }

    /** Releases {@code gone}: its cards disposed first, then every inlay, then every highlighter. */
    private static void release(List<Drawn> gone) {
        disposeReleasedCards(gone);
        releaseAll(gone.stream().map(Drawn::inlay).toList());
        releaseAll(gone.stream().flatMap(entry -> entry.marks().stream()).toList());
    }

    /**
     * Disposes the cards the release detaches, before their inlays go: a
     * late completion on a detached card then changes nothing (T4's
     * disposal contract, invoked by the inlay's owner).
     */
    private static void disposeReleasedCards(List<Drawn> gone) {
        for (Drawn entry : gone) {
            try {
                disposeCard(entry.card());
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Disposing a released finding card failed", e);
            }
        }
    }

    /** Releases every handle even when an earlier one throws; the layer forgot them before any release runs. */
    private static void releaseAll(List<Owned> owned) {
        for (Owned handle : owned) {
            try {
                handle.release();
            } catch (RuntimeException e) {
                // Complete cleanup outranks the first failure: the remaining
                // handles are still released and the unexpected failure is
                // logged, never silently swallowed.
                LOG.log(Level.WARNING, "Releasing a review diff decoration failed", e);
            }
        }
    }

    /** Disposes the layer's own card type; any other card component has no disposal contract. */
    static void disposeCard(JComponent card) {
        if (card instanceof FindingInlayCard findingCard) {
            findingCard.dispose();
        }
    }

    private static void requireEdt() {
        if (!EventQueue.isDispatchThread()) {
            throw new IllegalStateException("ReviewDiffInlays must be used on the EDT");
        }
    }

    // ---- production adapters ------------------------------------------------

    /** The production host conversion: unified and two-side text viewers only. */
    static ViewerHost hostFor(FrameDiffTool.DiffViewer viewer) {
        if (viewer instanceof UnifiedDiffViewer unified) {
            return new UnifiedHost(unified);
        }
        if (viewer instanceof TwosideTextDiffViewer twoside) {
            return new TwosideHost(twoside);
        }
        return null; // binary or unknown: no editor lines to decorate
    }

    private static Optional<String> pathOf(ContentDiffRequest request) {
        if (request == null) {
            return Optional.empty();
        }
        ReviewDiffRequests.RequestContext context = request.getUserData(ReviewDiffRequests.CONTEXT_KEY);
        return context == null ? Optional.empty() : Optional.of(context.path());
    }

    private static DiffViewerListener afterRediff(Runnable decorate) {
        return new DiffViewerListener() {
            @Override
            protected void onAfterRediff() {
                decorate.run();
            }
        };
    }

    /** Shared plumbing for the two text viewers: request path, rediff state, after-rediff hook. */
    private abstract static class TextHost implements ViewerHost {
        abstract DiffViewerBase viewer();

        @Override public Optional<String> requestPath() { return pathOf(viewer().getRequest()); }

        @Override public boolean rediffPending() { return viewer().hasPendingRediff(); }

        @Override public void onAfterRediff(Runnable decorate) { viewer().addListener(afterRediff(decorate)); }

        @Override public boolean stale() {
            ContentDiffRequest request = viewer().getRequest();
            ReviewDiffContents.Staleness staleness =
                    request == null ? null : request.getUserData(ReviewDiffContents.STALENESS_KEY);
            return staleness != null && staleness.isStale();
        }

        @Override public void onStale(Runnable callback) {
            ContentDiffRequest request = viewer().getRequest();
            ReviewDiffContents.Staleness staleness =
                    request == null ? null : request.getUserData(ReviewDiffContents.STALENESS_KEY);
            if (staleness != null) {
                staleness.onStale(callback);
            }
        }
    }

    /** The unified host: one oneside editor; side lines map through transferLineToOneside. */
    private static final class UnifiedHost extends TextHost {
        private final UnifiedDiffViewer viewer;

        UnifiedHost(UnifiedDiffViewer viewer) {
            this.viewer = Objects.requireNonNull(viewer, "viewer");
        }

        @Override DiffViewerBase viewer() { return viewer; }

        @Override public EditorHost editorOn(Side side) {
            List<? extends Editor> editors = viewer.getHighlightEditors();
            if (editors.isEmpty() || !(editors.get(0) instanceof EditorEx editor)) {
                return null;
            }
            return editorHost(editor);
        }

        @Override public int oneSideLine(Side side, int line) { return viewer.transferLineToOneside(side, line); }
    }

    /** The two-side host: each placement decorates its own side's editor. */
    private static final class TwosideHost extends TextHost {
        private final TwosideTextDiffViewer viewer;

        TwosideHost(TwosideTextDiffViewer viewer) {
            this.viewer = Objects.requireNonNull(viewer, "viewer");
        }

        @Override DiffViewerBase viewer() { return viewer; }

        @Override public EditorHost editorOn(Side side) {
            EditorEx editor = viewer.getEditor(side);
            return editor == null ? null : editorHost(editor);
        }

        @Override public int oneSideLine(Side side, int line) { return line; }
    }

    /** The production editor adapter: the platform inlay and gutter-mark APIs. */
    static EditorHost editorHost(EditorEx editor) {
        return new EditorHost() {
            @Override
            public int lineCount() {
                return editor.getDocument().getLineCount();
            }

            @Override public Owned insertCardAfter(int line, JComponent card) {
                // The card spans the editor's text width and wraps inside it;
                // the anchor line's own indentation becomes the card's left
                // inset, so the card reads as belonging to that code.
                int indent = indentWidth(editor, line);
                card.setBorder(JBUI.Borders.empty(4, indent + 4, 4, 12));
                FindingInlayContainer container = new FindingInlayContainer(card, () -> textWidth(editor));
                Inlay<?> inlay = EditorComponentInlaysUtilKt.insertComponentAfter(
                        editor, line, container, 0, NO_GUTTER_RENDERER);
                if (inlay == null) {
                    // InlayModel can refuse the inlay (verified on 263:
                    // addBlockElement answers null, and the Kotlin signature
                    // does not check it): the card never attached, so it is
                    // disposed here — no completion path may revive a
                    // never-shown card — and the handle is a safe no-op.
                    disposeCard(card);
                    return () -> { };
                }
                // The card growing or shrinking on its own (a reply, a re-wrap at the
                // width the layout really gave it) must re-measure the inlay too.
                container.onSizeChange(() -> {
                    if (inlay.isValid()) {
                        inlay.update();
                    }
                });
                // The editor resizing — or first showing, which is how a
                // decoration attached before the diff tab was laid out
                // recovers its real width — must re-measure the inlay: the
                // container's preferred size follows the live text width,
                // and update() makes the platform re-read it. The listener
                // dies with the inlay (the release below), never with the
                // editor — a released decoration must not keep watching.
                ComponentAdapter resize = new ComponentAdapter() {
                    @Override public void componentResized(ComponentEvent event) {
                        if (inlay.isValid()) {
                            inlay.update();
                        }
                    }

                    @Override public void componentShown(ComponentEvent event) {
                        if (inlay.isValid()) {
                            inlay.update();
                        }
                    }
                };
                editor.getScrollPane().addComponentListener(resize);
                // Validity is the disposal check (an inlay goes invalid with
                // its editor); anything else that fails propagates and is
                // logged by the layer, not swallowed here.
                return () -> {
                    editor.getScrollPane().removeComponentListener(resize);
                    if (inlay.isValid()) {
                        inlay.dispose();
                    }
                };
            }

            @Override public Owned addFindingRange(int startLine, int endLine, ReviewAnnotation finding) {
                Document document = editor.getDocument();
                TextAttributes attributes = new TextAttributes();
                attributes.setErrorStripeColor(editor.getColorsScheme()
                        .getAttributes(SeverityPresentation.stripeKey(finding.effectiveSeverity()))
                        .getErrorStripeColor());
                RangeHighlighter highlighter = editor.getMarkupModel().addRangeHighlighter(
                        document.getLineStartOffset(startLine), document.getLineEndOffset(endLine),
                        HighlighterLayer.ADDITIONAL_SYNTAX, attributes, HighlighterTargetArea.LINES_IN_RANGE);
                highlighter.setErrorStripeTooltip(finding.displayTitle());
                highlighter.setThinErrorStripeMark(false);
                return () -> {
                    if (!editor.isDisposed() && highlighter.isValid()) {
                        editor.getMarkupModel().removeHighlighter(highlighter);
                    }
                };
            }

            @Override public Owned addGutterMark(int line, ReviewAnnotation finding) {
                RangeHighlighter highlighter = editor.getMarkupModel()
                        .addLineHighlighter(line, HighlighterLayer.ADDITIONAL_SYNTAX, null);
                highlighter.setGutterIconRenderer(new SeverityGutterIcon(finding));
                // Disposal checks: a disposed editor's markup model is gone
                // and the highlighter is invalidated with it. Anything else
                // that fails propagates and is logged by the layer.
                return () -> {
                    if (!editor.isDisposed() && highlighter.isValid()) {
                        editor.getMarkupModel().removeHighlighter(highlighter);
                    }
                };
            }
        };
    }

    // ---- the inlay geometry -------------------------------------------------

    /**
     * The pixel width of the anchor line's leading whitespace — the indent the
     * card's left inset aligns with. Tabs expand to tab stops at the editor's
     * tab size; the plain-text font's space width converts columns to pixels.
     * Best effort: a degenerate editor (no font metrics yet, no project for
     * the tab size) measures nothing and the card sits at the margin.
     */
    static int indentWidth(EditorEx editor, int line) {
        var document = editor.getDocument();
        if (line < 0 || line >= document.getLineCount()) {
            return 0;
        }
        int start = document.getLineStartOffset(line);
        int end = document.getLineEndOffset(line);
        CharSequence text = document.getCharsSequence();
        int firstNonWhitespace = start;
        while (firstNonWhitespace < end
                && (text.charAt(firstNonWhitespace) == ' ' || text.charAt(firstNonWhitespace) == '\t')) {
            firstNonWhitespace++;
        }
        if (firstNonWhitespace == start) {
            return 0;
        }
        int tabSize = editor.getProject() == null
                ? 4 : Math.max(1, editor.getSettings().getTabSize(editor.getProject()));
        int columns = 0;
        for (int i = start; i < firstNonWhitespace; i++) {
            columns = text.charAt(i) == '\t' ? (columns / tabSize + 1) * tabSize : columns + 1;
        }
        FontMetrics metrics = editor.getContentComponent()
                .getFontMetrics(editor.getColorsScheme().getFont(EditorFontType.PLAIN));
        int width = columns * metrics.charWidth(' ');
        int viewport = textWidth(editor);
        return viewport > 0 ? Math.min(width, viewport / 2) : width;
    }

    /**
     * The width the card wraps at: the diff editor's viewport width, minus a
     * little so the card's border clears the editor's own vertical scrollbar.
     * Zero before the editor is laid out — the container falls back to the
     * card's own preferred size until the first resize fires.
     */
    private static int textWidth(EditorEx editor) {
        int viewport = editor.getScrollPane().getViewport().getWidth();
        return Math.max(0, viewport - 16);
    }

    /** The severity gutter mark: its icon, and the finding's title as the tooltip. */
    private static final class SeverityGutterIcon extends GutterIconRenderer {

        private final ReviewAnnotation finding;

        SeverityGutterIcon(ReviewAnnotation finding) {
            this.finding = Objects.requireNonNull(finding, "finding");
        }

        @Override public Icon getIcon() { return SeverityPresentation.icon(finding.effectiveSeverity()); }

        @Override public String getTooltipText() { return finding.displayTitle(); }

        @Override public AnAction getClickAction() { return null; }

        @Override public boolean equals(Object other) {
            return other instanceof SeverityGutterIcon icon && finding.equals(icon.finding);
        }

        @Override public int hashCode() { return finding.hashCode(); }
    }
}
