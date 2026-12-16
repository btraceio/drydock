package app.drydock.intellij.editorqa;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.Inlay;
import com.intellij.openapi.editor.InlayModel;
import com.intellij.openapi.editor.event.EditorFactoryEvent;
import com.intellij.openapi.editor.event.EditorFactoryListener;
import com.intellij.openapi.editor.ex.EditorEx;
import com.intellij.openapi.util.Disposer;
import org.jetbrains.annotations.NotNull;

import app.drydock.editorqa.EditorAskAnchorValidator;
import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.editorqa.EditorAskPorts.Result;
import app.drydock.intellij.editorqa.EditorAskAction.Draft;

/** Owns interactive blocks; collapsing a view does not release its draft, marker, or pending turn. EDT. */
final class EditorAskInlinePresenter implements Disposable {
    /** Interactive blocks one editor may hold at once; a further open is refused. */
    static final int MAX_OPEN_BLOCKS = 160;
    /** Exchange ids one block remembers for its collapse state; the oldest is forgotten first. */
    static final int MAX_BLOCK_EXCHANGES = 160;

    private final class OpenBlock {
        final Draft draft;
        final EditorEx editor;
        final EditorAskInlineBlock panel;
        final EditorAskInlayPlacement placement;
        final Disposable listeners = Disposer.newDisposable("inline ask block listeners");
        final LinkedHashSet<String> exchanges = new LinkedHashSet<>();
        boolean hidden;
        boolean disposed;

        OpenBlock(Draft draft, EditorEx editor) {
            this.draft = draft;
            this.editor = editor;
            placement = new EditorAskInlayPlacement(editor);
            String heading = EditorAskThreadPanel.heading(draft.checkout().relativePath(), draft.range(),
                    draft.side());
            panel = new EditorAskInlineBlock(heading, draft.checkout().checkout().toString(), model,
                    question -> submit.apply(draft, question), this::admitted, () -> setCollapsed(true),
                    draft.side(), draft.viewer(), draft.conversion(), freeze);
            panel.resizeWith(placement::updateSize);
            if (draft.initial() != null) {
                panel.seed(draft.initial());
            }
        }

        void install() {
            editor.getInlayModel().addListener(new InlayModel.Listener() {
                @Override
                public void onRemoved(@NotNull Inlay<?> removed) {
                    if (placement.owns(removed) && blocks(editor).contains(OpenBlock.this)) {
                        close(OpenBlock.this);
                    }
                }
            }, listeners);
            if (draft.initial() != null) {
                exchanges.add(draft.initial().id());
            }
        }

        void admitted(String id) {
            exchanges.add(id);
            if (exchanges.size() > MAX_BLOCK_EXCHANGES) {
                exchanges.removeFirst();
            }
            collapse.set(List.of(id), hidden);
            if (!disposed) {
                changed(editor);
            }
        }

        boolean setCollapsed(boolean value) {
            if (editor.isDisposed() || !draft.marker().isValid()) {
                return false;
            }
            int line = editor.getDocument().getLineNumber(EditorAskAnchorValidator.cardLineOffset(
                    draft.marker().getStartOffset(), draft.marker().getEndOffset()));
            boolean mounted;
            try {
                mounted = value ? placement.collapse(line, () -> setCollapsed(false))
                        : placement.expand(line, panel, draft.marker().getStartOffset(), draft.marker().getEndOffset());
            } catch (RuntimeException | Error e) {
                // A failed mount leaves neither block nor gutter marker: close the block rather than keep
                // an unreachable draft. A block not yet installed is unwound by open().
                close(OpenBlock.this);
                throw e;
            }
            if (mounted) {
                hidden = value;
                collapse.set(exchanges, value);
                if (!value) {
                    panel.focusDraft();
                }
            }
            return mounted;
        }

        void disposeView() {
            disposed = true;
            panel.dispose();
            Disposer.dispose(listeners);
            placement.clear();
        }
    }

    private final EditorAskUiModel model;
    private final EditorAskInlayPresenter historyInlays;
    private final EditorAskCollapseState collapse;
    private final BiFunction<Draft, String, CompletableFuture<Result>> submit;
    /** Persists a converted thread's records and republishes them; the store and model live in the service. */
    private final BiConsumer<String, List<EditorAskRecord>> freeze;
    private final Map<Editor, List<OpenBlock>> open = new HashMap<>();
    private final List<Runnable> listeners = new ArrayList<>();

    EditorAskInlinePresenter(Disposable parent, EditorAskUiModel model, EditorAskInlayPresenter historyInlays,
                             EditorAskCollapseState collapse,
                             BiFunction<Draft, String, CompletableFuture<Result>> submit) {
        this(parent, model, historyInlays, collapse, submit, (root, records) -> { });
    }

    EditorAskInlinePresenter(Disposable parent, EditorAskUiModel model, EditorAskInlayPresenter historyInlays,
                             EditorAskCollapseState collapse,
                             BiFunction<Draft, String, CompletableFuture<Result>> submit,
                             BiConsumer<String, List<EditorAskRecord>> freeze) {
        this.model = model;
        this.historyInlays = historyInlays;
        this.collapse = collapse;
        this.submit = submit;
        this.freeze = freeze;
        historyInlays.activeThreads(this::absorb);
        Disposer.register(parent, this);
        EditorFactory.getInstance().addEditorFactoryListener(new EditorFactoryListener() {
            @Override
            public void editorReleased(@NotNull EditorFactoryEvent event) {
                close(event.getEditor());
            }
        }, this);
    }

    boolean open(Draft next) {
        if (!(next.editor() instanceof EditorEx editor) || editor.isDisposed() || !next.marker().isValid()) {
            return false;
        }
        OpenBlock existing = blocks(editor).stream().filter(b -> sameSelection(b.draft, next))
                .findFirst().orElse(null);
        if (existing != null) {
            if (existing.hidden && !existing.setCollapsed(false)) {
                return false;
            }
            existing.panel.focusDraft();
            next.release();
            return true;
        }
        if (blocks(editor).size() >= MAX_OPEN_BLOCKS) {
            return false;
        }
        OpenBlock block = new OpenBlock(next, editor);
        try {
            if (!block.setCollapsed(false)) {
                block.disposeView();
                return false;
            }
        } catch (RuntimeException e) {
            block.disposeView();
            throw e;
        }
        open.computeIfAbsent(editor, unused -> new ArrayList<>()).add(block);
        block.install();
        changed(editor);
        return true;
    }

    boolean absorb(Editor editor, int start, int end, String path, EditorAskDiffOrigin side,
                   List<EditorAskRecord> records) {
        if (records.isEmpty()) {
            return false;
        }
        for (OpenBlock block : blocks(editor)) {
            var draft = block.draft;
            if (!draft.marker().isValid() || draft.marker().getStartOffset() != start
                    || draft.marker().getEndOffset() != end || !path.equals(draft.checkout().relativePath())
                    || side != draft.side() || !draft.selectedText().equals(records.getFirst().selectedText())) {
                continue;
            }
            var added = records.stream().map(EditorAskRecord::id).filter(block.exchanges::add).toList();
            collapse.set(added, block.hidden);
            block.panel.merge(records);
            return true;
        }
        return false;
    }

    Runnable addViewListener(Runnable listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    private void changed(Editor editor) {
        historyInlays.refreshEditor(editor);
        List.copyOf(listeners).forEach(Runnable::run);
    }

    private List<OpenBlock> blocks(Editor editor) {
        return open.getOrDefault(editor, List.of());
    }

    private static boolean sameSelection(Draft a, Draft b) {
        return a.marker().isValid() && a.marker().getStartOffset() == b.marker().getStartOffset()
                && a.marker().getEndOffset() == b.marker().getEndOffset()
                && a.checkout().checkout().equals(b.checkout().checkout())
                && a.checkout().relativePath().equals(b.checkout().relativePath())
                && a.side() == b.side()
                && a.selectedText().equals(b.selectedText());
    }

    private void close(OpenBlock block) {
        var blocks = open.get(block.editor);
        if (blocks == null || !blocks.remove(block)) {
            return;
        }
        if (blocks.isEmpty()) {
            open.remove(block.editor);
        }
        block.disposeView();
        block.draft.release();
        changed(block.editor);
    }

    private void close(Editor editor) {
        var blocks = open.remove(editor);
        if (blocks != null) {
            for (var block : blocks) {
                block.disposeView();
                block.draft.release();
            }
        }
    }

    @Override
    public void dispose() {
        listeners.clear();
        for (Editor editor : List.copyOf(open.keySet())) {
            close(editor);
        }
    }
}
