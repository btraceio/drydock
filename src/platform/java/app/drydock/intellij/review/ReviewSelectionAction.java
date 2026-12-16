package app.drydock.intellij.review;

import com.intellij.codeInsight.hint.HintManager;
import com.intellij.diff.FrameDiffTool;
import com.intellij.diff.tools.util.DiffDataKeys;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.ex.ActionUtil;
import com.intellij.openapi.project.DumbAwareAction;
import org.jetbrains.annotations.NotNull;

/** Opens the review comment composer for a selection in a tagged Drydock review diff. */
public final class ReviewSelectionAction extends DumbAwareAction {
    /** The label in the selection toolbar, beside Ask Agent: short, and with no ellipsis, as toolbar buttons carry none. */
    static final String TOOLBAR_TEXT = "Comment";

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.EDT;
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        if (e.isFromActionToolbar()) {
            // The selection toolbar shows icons only unless asked; labelled like Ask Agent beside it.
            e.getPresentation().putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true);
            e.getPresentation().setText(TOOLBAR_TEXT);
        }
        e.getPresentation().setEnabledAndVisible(ReviewAskSelection.isDrydockReview(e.getData(DiffDataKeys.DIFF_REQUEST))
                && e.getProject() != null && e.getData(CommonDataKeys.EDITOR) != null);
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        var project = e.getProject();
        var editor = e.getData(CommonDataKeys.EDITOR);
        FrameDiffTool.DiffViewer viewer = e.getData(DiffDataKeys.DIFF_VIEWER);
        var context = ReviewAskSelection.context(e.getData(DiffDataKeys.DIFF_REQUEST));
        if (project == null || editor == null || context == null) {
            return;
        }
        if (viewer == null) {
            HintManager.getInstance().showErrorHint(editor, "The review diff is not ready yet");
            return;
        }
        // The composer opens in the diff, under the selection; a selection it cannot go on says why here.
        ReviewTabProvider.compose(project, viewer, ReviewSelection.of(viewer, editor, context.path()))
                .ifPresent(refusal -> HintManager.getInstance().showErrorHint(editor, refusal));
    }
}
