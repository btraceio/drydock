package app.drydock.intellij.editorqa;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.intellij.codeInsight.hint.HintManager;
import com.intellij.diff.FrameDiffTool;
import com.intellij.diff.tools.util.DiffDataKeys;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.ex.ActionUtil;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.EditorKind;
import com.intellij.openapi.editor.RangeMarker;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import org.jetbrains.annotations.NotNull;

import app.drydock.editorqa.EditorAskAnchor;
import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskLimits;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.editorqa.EditorAskRecord.TextRange;
import app.drydock.intellij.review.ReviewAskSelection;
import app.drydock.intellij.review.ReviewDiffRequests;
import app.drydock.state.json.JsonValue;

/** Freezes a selection on the EDT, resolves its checkout in the background, then opens an inline draft. */
public final class EditorAskAction extends AnAction implements DumbAware {
    /** The label in the selection toolbar: no ellipsis, as toolbar buttons carry none. */
    static final String TOOLBAR_TEXT = "Ask Agent";

    static final String PROGRESS_TITLE = "Ask Agent: checking the checkout…";
    private static final Key<Boolean> PREPARING = Key.create("drydock.editorAsk.preparing");
    private static final AtomicReference<Dispatcher> DISPATCHER = new AtomicReference<>();

    /**
     * The view owns the marker; only immutable selection data crosses to the submission worker.
     * {@code side} is the review revision asked about, null for an ordinary source file.
     */
    record Draft(Project project, Editor editor, EditorAskCheckoutResolver.Resolution checkout, TextRange range,
                 String selectedText, RangeMarker marker, Supplier<JsonValue> anchor, EditorAskDiffOrigin side,
                 EditorAskRecord initial, FrameDiffTool.DiffViewer viewer,
                 ReviewDiffRequests.AskSource.Conversion conversion) {

        /** The draft as every editor (non-review) call site builds it: no review conversion. */
        Draft(Project project, Editor editor, EditorAskCheckoutResolver.Resolution checkout, TextRange range,
              String selectedText, RangeMarker marker, Supplier<JsonValue> anchor, EditorAskDiffOrigin side,
              EditorAskRecord initial) {
            this(project, editor, checkout, range, selectedText, marker, anchor, side, initial, null, null);
        }

        void release() {
            marker.dispose();
        }
    }

    /** Opens a draft on the EDT and takes ownership of its marker only on success. */
    public interface Dispatcher {
        boolean open(Draft draft);
    }

    public static void install(Dispatcher dispatcher) {
        DISPATCHER.set(Objects.requireNonNull(dispatcher, "dispatcher"));
    }

    public static void uninstall(Dispatcher dispatcher) {
        DISPATCHER.compareAndSet(dispatcher, null);
    }

    /** Runs blocking resolution off the EDT with visible progress; calls back on the EDT exactly once. */
    interface Launcher {
        void launch(Project project, String title, Supplier<EditorAskCheckoutResolver.Outcome> work,
                    Consumer<EditorAskCheckoutResolver.Outcome> onEdt);
    }

    record Wiring(Supplier<Dispatcher> dispatcher, Function<Path, EditorAskCheckoutResolver.Outcome> resolver,
                  Launcher launcher, BiConsumer<Editor, String> refusals) {
    }

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.EDT;
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        boolean diff = diffContext(e);
        var request = e.getData(DiffDataKeys.DIFF_REQUEST);
        if (e.getProject() == null || editor == null || (diff ? !ReviewAskSelection.isDrydockReview(request)
                : editor.getEditorKind() != EditorKind.MAIN_EDITOR)) {
            e.getPresentation().setEnabledAndVisible(false);
            return;
        }
        boolean installed = DISPATCHER.get() != null;
        Optional<String> reason = diff ? ReviewAskSelection.refusal(request, editor).or(() -> unavailable(editor, installed))
                : disabledReason(editor, installed);
        e.getPresentation().setVisible(true);
        if (e.isFromActionToolbar()) {
            // The selection toolbar shows icons only unless asked; labelled like Air's Ask AI beside it.
            e.getPresentation().putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true);
            e.getPresentation().setText(TOOLBAR_TEXT);
        }
        e.getPresentation().setEnabled(reason.isEmpty());
        e.getPresentation().setDescription(reason.orElse("Ask the agent about the selected code"));
    }

    /** Source-editor eligibility; a diff selection is judged by {@link ReviewAskSelection#refusal} instead. */
    static Optional<String> disabledReason(Editor editor, boolean dispatcherInstalled) {
        return unavailable(editor, dispatcherInstalled).or(() -> EditorAskCapture.refusal(editor));
    }

    private static Optional<String> unavailable(Editor editor, boolean installed) {
        if (!installed) {
            return Optional.of("Editor questions are not available yet");
        }
        if (editor != null && PREPARING.get(editor) != null) {
            return Optional.of("A question is already being prepared");
        }
        return Optional.empty();
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        if (project == null || editor == null) {
            return;
        }
        if (diffContext(e)) {
            var request = e.getData(DiffDataKeys.DIFF_REQUEST);
            if (ReviewAskSelection.isDrydockReview(request)) {
                ReviewAskSelection.open(project, editor, e.getData(DiffDataKeys.DIFF_VIEWER), request);
            }
        } else {
            begin(project, editor, productionWiring());
        }
    }

    private static boolean diffContext(AnActionEvent e) {
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        return e.getData(DiffDataKeys.DIFF_REQUEST) != null || e.getData(DiffDataKeys.DIFF_VIEWER) != null
                || (editor != null && editor.getEditorKind() == EditorKind.DIFF);
    }

    static Wiring productionWiring() {
        return new Wiring(DISPATCHER::get, EditorAskCheckoutResolver.production()::resolve, new ProgressLauncher(),
                (editor, reason) -> HintManager.getInstance().showErrorHint(editor, reason));
    }

    /** Ordinary source files retain their existing eligibility, immutable snapshot and live anchor. */
    static void begin(Project project, Editor editor, Wiring wiring) {
        Optional<String> refusal = disabledReason(editor, wiring.dispatcher().get() != null);
        if (refusal.isPresent()) {
            wiring.refusals().accept(editor, refusal.get());
            return;
        }
        try {
            prepareSource(project, editor, wiring, EditorAskCapture.capture(editor), null);
        } catch (IllegalArgumentException | EditorAskLimits.RejectedInputException e) {
            wiring.refusals().accept(editor, e.getMessage());
        }
    }

    /** Reopens a verified historical source selection inline, without moving the caret or selecting text. */
    static void beginFollowUp(Project project, Editor editor, int start, int end, EditorAskRecord exchange) {
        beginFollowUp(project, editor, start, end, exchange, productionWiring());
    }

    static void beginFollowUp(Project project, Editor editor, int start, int end, EditorAskRecord exchange,
                              Wiring wiring) {
        Optional<String> refusal = unavailable(editor, wiring.dispatcher().get() != null);
        if (refusal.isPresent()) {
            wiring.refusals().accept(editor, refusal.get());
            return;
        }
        try {
            var capture = ReadAction.compute(() -> EditorAskCapture.capture(editor, start, end));
            if (!exchange.selectedText().equals(capture.selectedText())) {
                capture.release();
                wiring.refusals().accept(editor, "The selected text changed; select it again");
                return;
            }
            prepareSource(project, editor, wiring, capture, exchange);
        } catch (IllegalArgumentException | EditorAskLimits.RejectedInputException e) {
            wiring.refusals().accept(editor, e.getMessage());
        }
    }

    private static void prepareSource(Project project, Editor editor, Wiring wiring,
                                      EditorAskCapture.Snapshot capture, EditorAskRecord initial) {
        prepare(project, editor, wiring, () -> wiring.resolver().apply(capture.file()), capture.marker(),
                where -> new Draft(project, editor, where, capture.range(), capture.selectedText(), capture.marker(),
                        () -> EditorAskAnchor.capture(where.checkout().toString(), where.relativePath(),
                                capture.document(), capture.range().startOffset(), capture.range().endOffset())
                                .toJson(), null, initial));
    }

    /** Entry for the tagged local review viewer, which can show a file that doesn't exist on disk. EDT. */
    public static void beginReview(Project project, Editor editor, FrameDiffTool.DiffViewer viewer, Path checkout,
                                   String basePath, String headPath, Document left, Document right,
                                   ReviewDiffRequests.AskSource.Conversion conversion) {
        Wiring wiring = productionWiring();
        Optional<String> refusal = unavailable(editor, wiring.dispatcher().get() != null);
        if (refusal.isPresent()) {
            wiring.refusals().accept(editor, refusal.get());
            return;
        }
        try {
            var capture = EditorAskDiffSelection.capture(viewer, editor, left, right);
            String path = capture.side() == EditorAskDiffOrigin.BASE ? basePath : headPath;
            prepare(project, editor, wiring, () -> EditorAskCheckoutResolver.production().resolveReview(checkout, path),
                    capture.marker(), where -> new Draft(project, editor, where, capture.range(), capture.text(),
                            capture.marker(), () -> capture.side().atRevision(capture.sourceContent()),
                            capture.side(), null, viewer, conversion));
        } catch (IllegalArgumentException | EditorAskLimits.RejectedInputException e) {
            wiring.refusals().accept(editor, e.getMessage());
        }
    }

    /** A prepared draft takes the marker; every other completion frees it and clears the per-editor gate. */
    private static void prepare(Project project, Editor editor, Wiring wiring,
                                Supplier<EditorAskCheckoutResolver.Outcome> work, RangeMarker marker,
                                Function<EditorAskCheckoutResolver.Resolution, Draft> draft) {
        editor.putUserData(PREPARING, Boolean.TRUE);
        boolean launched = false;
        try {
            wiring.launcher().launch(project, PROGRESS_TITLE, work,
                    outcome -> finish(project, editor, wiring, marker, draft, outcome));
            launched = true;
        } finally {
            if (!launched) {
                editor.putUserData(PREPARING, null);
                marker.dispose();
            }
        }
    }

    private static void finish(Project project, Editor editor, Wiring wiring, RangeMarker marker,
                               Function<EditorAskCheckoutResolver.Resolution, Draft> draft,
                               EditorAskCheckoutResolver.Outcome outcome) {
        boolean adopted = false;
        try {
            if (project.isDisposed() || editor.isDisposed()) {
                return;
            }
            if (!marker.isValid()) {
                wiring.refusals().accept(editor, "The selected lines are no longer shown");
                return;
            }
            if (outcome instanceof EditorAskCheckoutResolver.Refused refused) {
                wiring.refusals().accept(editor, refused.reason());
                return;
            }
            Dispatcher dispatcher = wiring.dispatcher().get();
            if (dispatcher != null) {
                var where = ((EditorAskCheckoutResolver.Resolved) outcome).resolution();
                adopted = dispatcher.open(draft.apply(where));
            }
            if (!adopted) {
                wiring.refusals().accept(editor, "The inline question could not be opened");
            }
        } finally {
            editor.putUserData(PREPARING, null);
            if (!adopted) {
                marker.dispose();
            }
        }
    }

    /** Non-cancellable checkout validation; onFinished runs even on task failure. */
    private static final class ProgressLauncher implements Launcher {
        @Override
        public void launch(Project project, String title, Supplier<EditorAskCheckoutResolver.Outcome> work,
                           Consumer<EditorAskCheckoutResolver.Outcome> onEdt) {
            ProgressManager.getInstance().run(new Task.Backgroundable(project, title, false) {
                private volatile EditorAskCheckoutResolver.Outcome outcome =
                        new EditorAskCheckoutResolver.Refused("The checkout check did not finish");

                @Override
                public void run(@NotNull ProgressIndicator indicator) {
                    indicator.setIndeterminate(true);
                    try {
                        outcome = work.get();
                    } catch (RuntimeException | Error e) {
                        outcome = new EditorAskCheckoutResolver.Refused("The checkout check failed");
                        throw e;
                    }
                }

                @Override
                public void onFinished() {
                    onEdt.accept(outcome);
                }
            });
        }
    }
}
