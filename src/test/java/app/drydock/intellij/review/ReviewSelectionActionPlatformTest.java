package app.drydock.intellij.review;

import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.diff.tools.util.DiffDataKeys;
import com.intellij.diff.util.Side;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionUiKind;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.openapi.actionSystem.ex.ActionUtil;
import com.intellij.openapi.actionSystem.impl.SimpleDataContext;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/** The review diff's selection action: registered in the diff editor's popup, shown only in a review diff. */
public class ReviewSelectionActionPlatformTest extends BasePlatformTestCase {

    public void testCommentOnSelectionIsInTheDiffEditorPopup() {
        AnAction action = ActionManager.getInstance().getAction("Drydock.Review.CommentOnSelection");
        assertNotNull("registered", action);
        AnAction group = ActionManager.getInstance().getAction("Diff.EditorPopupMenu");
        assertNotNull("the platform's diff editor popup group exists", group);
        List<String> ids = Arrays.stream(((DefaultActionGroup) group).getChildActionsOrStubs())
                .map(child -> ActionManager.getInstance().getId(child)).toList();
        assertTrue(ids.toString(), ids.contains("Drydock.Review.CommentOnSelection"));
        assertEquals("Ask follows Comment", ids.indexOf("Drydock.Review.CommentOnSelection") + 1,
                ids.indexOf("Drydock.EditorAsk.Ask"));
    }

    public void testTheSelectionToolbarShowsItWithAnIconAndALabel() {
        AnAction registered = ActionManager.getInstance().getAction("Drydock.Review.CommentOnSelection");
        assertNotNull("an icon, so the floating toolbar button is never blank",
                registered.getTemplatePresentation().getIcon());
        AnAction group = ActionManager.getInstance().getAction("Floating.CodeToolbar.Extensions");
        if (group instanceof DefaultActionGroup extensions) {
            List<String> ids = Arrays.stream(extensions.getChildActionsOrStubs())
                    .map(child -> ActionManager.getInstance().getId(child)).toList();
            assertTrue(ids.toString(), ids.contains("Drydock.Review.CommentOnSelection"));
        }
        AnAction action = new ReviewSelectionAction();
        Editor editor = EditorFactory.getInstance().createViewer(EditorFactory.getInstance().createDocument("a\n"),
                getProject());
        try {
            SimpleDiffRequest review = request();
            ReviewDiffRequests.applyUserData(review, new ReviewDiffRequests.RequestContext("A.java",
                    new ReviewDiffRequests.Plan("a\n", "a\n", List.of(), Side.RIGHT, 0)));
            AnActionEvent toolbar = AnActionEvent.createEvent(action, data(review, editor),
                    registered.getTemplatePresentation().clone(), "Floating.CodeToolbar", ActionUiKind.TOOLBAR, null);
            action.update(toolbar);
            assertTrue(toolbar.getPresentation().isEnabledAndVisible());
            assertEquals(ReviewSelectionAction.TOOLBAR_TEXT, toolbar.getPresentation().getText());
            assertEquals(Boolean.TRUE, toolbar.getPresentation().getClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR));

            Presentation popup = presentation(action, review, editor);
            assertNull("the popup menu keeps the full label", popup.getClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR));
        } finally {
            EditorFactory.getInstance().releaseEditor(editor);
        }
    }

    public void testItShowsOnlyInADrydockReviewDiffWithAnEditor() {
        AnAction action = new ReviewSelectionAction();
        Editor editor = EditorFactory.getInstance().createViewer(EditorFactory.getInstance().createDocument("a\n"),
                getProject());
        try {
            SimpleDiffRequest review = request();
            ReviewDiffRequests.applyUserData(review, new ReviewDiffRequests.RequestContext("A.java",
                    new ReviewDiffRequests.Plan("a\n", "a\n", List.of(), Side.RIGHT, 0)));
            assertTrue(visible(action, review, editor));
            assertFalse("another diff", visible(action, request(), editor));
            assertFalse("no editor", visible(action, review, null));
        } finally {
            EditorFactory.getInstance().releaseEditor(editor);
        }
    }

    public void testAskAgentRequiresALocalDrydockReviewButCommentDoesNot() {
        AnAction ask = ActionManager.getInstance().getAction("Drydock.EditorAsk.Ask");
        assertEquals("Ask Agent…", ask.getTemplatePresentation().getText());
        Editor editor = EditorFactory.getInstance().createViewer(EditorFactory.getInstance().createDocument("a\n"),
                getProject());
        try {
            var plan = new ReviewDiffRequests.Plan("a\n", "a\n", List.of(), Side.RIGHT, 0);
            SimpleDiffRequest local = request();
            ReviewDiffRequests.applyUserData(local, new ReviewDiffRequests.RequestContext("A.java", plan,
                    Optional.empty(), Optional.of(new ReviewDiffRequests.AskSource(Path.of("/review"),
                            Path.of("/repo"), "Old.java", "A.java", null))));
            SimpleDiffRequest other = request();
            ReviewDiffRequests.applyUserData(other, new ReviewDiffRequests.RequestContext("A.java", plan));
            editor.getSelectionModel().setSelection(0, 1);
            assertTrue(ReviewAskSelection.refusal(local, editor).isEmpty());
            assertTrue(presentation(ask, local, editor).isVisible());
            var remote = presentation(ask, other, editor);
            assertFalse("remote or unbound review", remote.isEnabled());
            assertEquals("Ask Agent needs a locally checked-out review", remote.getDescription());
            assertFalse("ordinary diff", presentation(ask, request(), editor).isVisible());
            assertTrue(visible(new ReviewSelectionAction(), other, editor));
        } finally {
            EditorFactory.getInstance().releaseEditor(editor);
        }
    }

    private boolean visible(AnAction action, SimpleDiffRequest request, Editor editor) {
        return presentation(action, request, editor).isEnabledAndVisible();
    }

    private Presentation presentation(AnAction action, SimpleDiffRequest request, Editor editor) {
        AnActionEvent event = TestActionEvent.createTestEvent(action, data(request, editor));
        action.update(event);
        return event.getPresentation();
    }

    private DataContext data(SimpleDiffRequest request, Editor editor) {
        SimpleDataContext.Builder data = SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, getProject())
                .add(DiffDataKeys.DIFF_REQUEST, request);
        if (editor != null) {
            data.add(CommonDataKeys.EDITOR, editor);
        }
        return data.build();
    }

    private static SimpleDiffRequest request() {
        return new SimpleDiffRequest("A.java", DiffContentFactory.getInstance().createEmpty(),
                DiffContentFactory.getInstance().createEmpty(), null, null);
    }
}
