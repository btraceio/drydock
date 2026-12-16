package app.drydock.intellij.review;

import java.util.List;
import java.util.Optional;

import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.editorqa.EditorAskAction;
import com.intellij.codeInsight.hint.HintManager;
import com.intellij.diff.FrameDiffTool;
import com.intellij.diff.contents.DiffContent;
import com.intellij.diff.contents.DocumentContent;
import com.intellij.diff.requests.ContentDiffRequest;
import com.intellij.diff.requests.DiffRequest;
import com.intellij.diff.tools.util.base.DiffViewerBase;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;

/** Connects one Ask Agent action to the tagged Drydock review request, not ordinary IntelliJ diffs. */
public final class ReviewAskSelection {
    private static final String LOCAL_ONLY = "Ask Agent needs a locally checked-out review";

    private ReviewAskSelection() { }

    static ReviewDiffRequests.RequestContext context(DiffRequest request) {
        return request != null && Boolean.TRUE.equals(request.getUserData(ReviewDiffRequests.REQUEST_KEY))
                ? request.getUserData(ReviewDiffRequests.CONTEXT_KEY) : null;
    }

    public static boolean isDrydockReview(DiffRequest request) {
        return context(request) != null;
    }

    public static Optional<String> refusal(DiffRequest request, Editor editor) {
        var context = context(request);
        if (context == null || context.askSource().isEmpty()) {
            return Optional.of(LOCAL_ONLY);
        }
        if (!editor.getSelectionModel().hasSelection()) {
            return Optional.of("Select the code to ask about");
        }
        return Optional.empty();
    }

    public static void open(Project project, Editor editor, FrameDiffTool.DiffViewer viewer, DiffRequest request) {
        Optional<String> why = refusal(request, editor);
        if (why.isPresent()) {
            HintManager.getInstance().showErrorHint(editor, why.get());
            return;
        }
        if (viewer == null) {
            HintManager.getInstance().showErrorHint(editor, "The review diff is not ready yet");
            return;
        }
        List<DiffContent> sides = request instanceof ContentDiffRequest content ? content.getContents() : List.of();
        if (sides.size() != 2) {
            HintManager.getInstance().showErrorHint(editor, "This diff layout does not support Ask Agent");
            return;
        }
        var source = context(request).askSource().orElseThrow();
        EditorAskAction.beginReview(project, editor, viewer, source.checkout(), source.basePath(), source.headPath(),
                document(sides.get(0)), document(sides.get(1)), source.conversion());
    }

    /** The viewer carries the same frozen checkout and side identities as its Ask action. */
    static void attachHistory(Project project, FrameDiffTool.DiffViewer viewer, ContentDiffRequest request) {
        var context = context(request);
        List<DiffContent> sides = request.getContents();
        if (!(viewer instanceof DiffViewerBase base) || context == null || context.askSource().isEmpty()
                || sides.size() != 2) {
            return;
        }
        DrydockPluginService.getInstance().editorAsk().ifPresent(service -> service.attachReview(project, base,
                context.askSource().orElseThrow(), document(sides.get(0)), document(sides.get(1))));
    }

    private static Document document(DiffContent content) {
        return content instanceof DocumentContent text ? text.getDocument() : null;
    }
}
