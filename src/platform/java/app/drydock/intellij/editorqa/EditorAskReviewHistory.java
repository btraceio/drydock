package app.drydock.intellij.editorqa;

import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.intellij.diff.tools.fragmented.UnifiedDiffViewer;
import com.intellij.diff.tools.util.base.DiffViewerBase;
import com.intellij.diff.tools.util.base.DiffViewerListener;
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer;
import com.intellij.diff.util.Side;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.ex.EditorEx;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;

import javax.swing.SwingUtilities;

import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.intellij.editorqa.EditorAskAction.Draft;
import app.drydock.intellij.review.ReviewDiffRequests.AskSource;

/** Restores saved review exchanges only in a viewer showing the exact side and revision originally asked about. */
final class EditorAskReviewHistory implements Disposable {
    private record Revision(Document document, CharSequence text, long stamp) {
        static Revision of(Document document) {
            return document == null ? null : new Revision(document, document.getImmutableCharSequence(),
                    document.getModificationStamp());
        }
    }

    private record Resolved(EditorAskCheckoutResolver.Resolution checkout, String baseDigest, String headDigest) { }
    private record Target(EditorEx editor, int start, int end) { }
    private static final class Card {
        final EditorAskInlayCard panel;
        final EditorAskInlayPlacement placement;
        final Target target;
        List<EditorAskRecord> records;
        boolean converting;

        Card(EditorAskInlayCard panel, EditorAskInlayPlacement placement, Target target, List<EditorAskRecord> records) {
            this.panel = panel;
            this.placement = placement;
            this.target = target;
            this.records = records;
        }

        List<String> ids() {
            return records.stream().map(EditorAskRecord::id).toList();
        }

        void dispose() {
            panel.dispose();
            placement.clear();
        }
    }

    private final Project project;
    private final DiffViewerBase viewer;
    private final AskSource source;
    private final Revision base;
    private final Revision head;
    private final EditorAskUiModel model;
    private final EditorAskInlinePresenter inline;
    private final EditorAskCollapseState collapse;
    private final Consumer<EditorAskRecord> openHistory;
    /** Persists a converted thread's records and republishes them (the service owns store and model). */
    private final BiConsumer<String, List<EditorAskRecord>> freeze;
    private final Map<String, Card> cards = new HashMap<>();
    private final Runnable unsubscribe;
    private final Runnable unsubscribeViews;
    private Resolved resolved;
    private volatile boolean disposed;

    EditorAskReviewHistory(Project project, DiffViewerBase viewer, AskSource source, Document left, Document right,
                           EditorAskReviewSetup setup, EditorAskUiModel model, EditorAskInlinePresenter inline,
                           EditorAskCollapseState collapse, Consumer<EditorAskRecord> openHistory, Executor io,
                           BiConsumer<String, List<EditorAskRecord>> freeze) {
        this.project = project;
        this.viewer = viewer;
        this.source = source;
        this.base = Revision.of(left);
        this.head = Revision.of(right);
        this.model = model;
        this.inline = inline;
        this.collapse = collapse;
        this.openHistory = openHistory;
        this.freeze = Objects.requireNonNull(freeze, "freeze");
        Disposer.register(viewer, this);
        unsubscribe = model.addListener(this::refresh);
        unsubscribeViews = inline.addViewListener(this::refresh);
        viewer.addListener(new DiffViewerListener() {
            @Override protected void onAfterRediff() { refresh(); }
        });
        CompletableFuture.supplyAsync(() -> {
            if (disposed) {
                return null;
            }
            // The same verification as a live review ask, shared by every hunk viewer of this attach cycle.
            var owner = setup.checkout(source.checkout(), source.headPath()).orElse(null);
            if (owner == null || disposed) {
                return null; // history is intact, but it has no verified placement here
            }
            String leftDigest = base == null ? null : setup.digest(base.document(), base.text(), base.stamp());
            String rightDigest = head == null ? null : setup.digest(head.document(), head.text(), head.stamp());
            return new Resolved(owner, leftDigest, rightDigest);
        }, io).whenComplete((result, error) -> ApplicationManager.getApplication().invokeLater(() -> {
            if (!disposed && result != null && error == null) {
                resolved = result;
                refresh();
            }
        }, ModalityState.any()));
    }

    private void refresh() {
        if (disposed || resolved == null || viewer.isDisposed()) {
            return;
        }
        var current = new HashMap<String, Card>();
        var threads = EditorAskThreads.review(model.rows(resolved.checkout().checkout().toString()),
                source.basePath(), source.headPath(), resolved.baseDigest(), resolved.headDigest());
        for (var records : threads) {
            var first = records.getFirst();
            var side = EditorAskDiffOrigin.fromJson(first.anchor()).orElseThrow();
            Target target = target(first, side);
            if (target == null || inline.absorb(target.editor(), target.start(), target.end(), first.relativeFile(),
                    side, records)) {
                continue;
            }
            String id = first.id();
            Card existing = cards.remove(id);
            if (existing != null && existing.target.equals(target)) {
                existing.records = records;
                existing.panel.update(records);
                current.put(id, existing);
                continue;
            }
            if (existing != null) {
                existing.dispose();
            }
            Card card = show(records, side, target);
            if (card != null) {
                current.put(id, card);
            }
        }
        cards.values().forEach(Card::dispose);
        cards.clear();
        cards.putAll(current);
    }

    private Target target(EditorAskRecord record, EditorAskDiffOrigin side) {
        var revision = side == EditorAskDiffOrigin.BASE ? base : head;
        if (revision == null || revision.document().getModificationStamp() != revision.stamp()) {
            return null;
        }
        var range = record.range();
        if (range.endOffset() > revision.text().length()) {
            return null;
        }
        Side which = side == EditorAskDiffOrigin.BASE ? Side.LEFT : Side.RIGHT;
        EditorEx editor;
        int start;
        if (viewer instanceof TwosideTextDiffViewer split) {
            editor = split.getEditor(which);
            start = range.startOffset();
        } else if (viewer instanceof UnifiedDiffViewer unified) {
            editor = unified.getEditor();
            int first = range.startLine();
            int last = revision.document().getLineNumber(range.endOffset() - 1);
            if (first > last) {
                return null;
            }
            int visible = unified.transferLineToOnesideStrict(which, first);
            if (visible < 0 || visible >= editor.getDocument().getLineCount()) {
                return null;
            }
            for (int line = first + 1; line <= last; line++) {
                if (unified.transferLineToOnesideStrict(which, line) != visible + line - first) {
                    return null;
                }
            }
            int prefix = EditorAskDiffSelection.linePrefix(editor.getDocument(), visible, revision.document(), first);
            if (prefix < 0) {
                return null;
            }
            start = editor.getDocument().getLineStartOffset(visible) + prefix + range.startColumn();
        } else {
            return null;
        }
        int end = start + record.selectedText().length();
        if (end > editor.getDocument().getTextLength() || !record.selectedText().contentEquals(
                editor.getDocument().getImmutableCharSequence().subSequence(start, end))) {
            return null;
        }
        return new Target(editor, start, end);
    }

    private Card show(List<EditorAskRecord> records, EditorAskDiffOrigin side, Target target) {
        var placement = new EditorAskInlayPlacement(target.editor());
        int line = target.editor().getDocument().getLineNumber(target.end() - 1);
        String id = records.getFirst().id();
        Runnable fold = () -> {
            Card card = cards.get(id);
            if (card != null && placement.collapse(line, () -> expand(id, line))) {
                collapse.set(card.ids(), true);
            }
        };
        var first = records.getFirst();
        String heading = EditorAskThreadPanel.heading(first.relativeFile(), first.range(), side);
        var panel = new EditorAskInlayCard(heading, records, ZoneId.systemDefault(), () -> {
            Card card = cards.get(id);
            if (card != null) {
                openHistory.accept(card.records.getLast());
            }
        }, () -> followUp(id, side), fold, () -> convert(id, side));
        panel.resizeWith(placement::updateSize);
        boolean installed = false;
        try {
            installed = records.stream().anyMatch(r -> collapse.isCollapsed(r.id()))
                    ? placement.collapse(line, () -> expand(id, line))
                    : placement.expand(line, panel, target.start(), target.end());
        } finally {
            if (!installed) {
                panel.dispose();
                placement.clear();
            }
        }
        return installed ? new Card(panel, placement, target, records) : null;
    }

    private void expand(String id, int line) {
        Card card = cards.get(id);
        if (card == null) {
            return;
        }
        boolean mounted = false;
        try {
            mounted = card.placement.expand(line, card.panel, card.target.start(), card.target.end());
        } catch (RuntimeException | Error e) {
            // A half-mounted card must not linger: drop it, the next refresh shows it afresh.
            cards.remove(id);
            card.dispose();
            throw e;
        }
        if (mounted) {
            collapse.set(card.ids(), false);
            card.panel.focusCollapse();
        }
    }

    /**
     * Offers the thread's last answer as a review comment through the review
     * tab's conversion; a stored comment freezes the whole thread. The card
     * sits out the attempt (a second click must not open a second composer).
     */
    private void convert(String id, EditorAskDiffOrigin side) {
        Card card = cards.get(id);
        var conversion = source.conversion();
        if (card == null || conversion == null || card.converting || resolved == null) {
            return;
        }
        EditorAskRecord answered = null;
        for (var record : card.records) {
            if (record.status() == EditorAskRecord.Status.ANSWERED) {
                answered = record;
            }
        }
        if (answered == null) {
            return;
        }
        card.converting = true;
        card.panel.converting(true);
        try {
            conversion.comment(answered, side, viewer, answered.answer()).whenComplete((result, error) ->
                    SwingUtilities.invokeLater(() -> {
                        card.converting = false;
                        if (card.panel.isDisposed()) {
                            return;
                        }
                        if (error != null) {
                            card.panel.converting(false);
                            card.panel.say(EditorAskService.reason(error));
                            return;
                        }
                        if (result.ok()) {
                            freeze.accept(resolved.checkout().checkout().toString(), card.records);
                            // the model republish drives refresh(); make the freeze visible at once
                            card.panel.update(card.records.stream().map(EditorAskRecord::withConverted).toList());
                        } else {
                            card.panel.converting(false);
                            if (result.refusal() != null) {
                                card.panel.say(result.refusal());
                            }
                        }
                    }));
        } catch (RuntimeException e) {
            card.converting = false;
            card.panel.converting(false);
            card.panel.say(EditorAskService.reason(e));
        }
    }

    private void followUp(String id, EditorAskDiffOrigin side) {
        var checkout = resolved.checkout();
        Card card = cards.get(id);
        var record = card == null ? null : card.records.getLast();
        Target target = record == null ? null : target(record, side);
        if (target == null) {
            return;
        }
        var marker = target.editor().getDocument().createRangeMarker(target.start(), target.end());
        var where = new EditorAskCheckoutResolver.Resolution(checkout.checkout(), checkout.catalogRoot(),
                checkout.topLevelIsCatalogRoot(), record.relativeFile());
        var draft = new Draft(project, target.editor(), where, record.range(), record.selectedText(), marker,
                record::anchor, side, record, viewer, source.conversion());
        boolean adopted = false;
        try {
            adopted = inline.open(draft);
        } finally {
            if (!adopted) {
                draft.release();
            }
        }
    }

    @Override
    public void dispose() {
        disposed = true;
        unsubscribe.run();
        unsubscribeViews.run();
        cards.values().forEach(Card::dispose);
        cards.clear();
    }
}
