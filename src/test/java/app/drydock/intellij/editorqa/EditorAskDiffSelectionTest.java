package app.drydock.intellij.editorqa;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.swing.SwingUtilities;

import app.drydock.domain.ManagedSessionId;
import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskHistoryStore;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.editorqa.EditorAskRecord.TextRange;
import app.drydock.intellij.review.ReviewDiffRequests.AskSource;
import app.drydock.state.json.JsonValue;
import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffContext;
import com.intellij.diff.contents.DocumentContent;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer;
import com.intellij.diff.tools.simple.SimpleDiffViewer;
import com.intellij.diff.util.Side;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

/** Diff coordinates come from the selected side, not from the merged viewer document. */
public class EditorAskDiffSelectionTest extends BasePlatformTestCase {
    public void testDeletedLineAndNextLineBoundaryMapToTheBase() {
        Document unified = doc("common\ndeleted here\nadded instead\ntail\n");
        Document base = doc("common\ndeleted here\ntail\n");
        Document head = doc("common\nadded instead\ntail\n");
        int start = unified.getLineStartOffset(1) + 8;
        int end = unified.getLineStartOffset(2);
        assertEquals(new TextRange(start, end, 1, 8, 2, 0),
                EditorAskDiffSelection.rangeOnSide(unified, base, start, end, "here\n",
                        n -> n == 2 ? -1 : n <= 1 ? n : n - 1).orElseThrow());
        assertTrue(EditorAskDiffSelection.rangeOnSide(unified, head, start, end, "here\n",
                n -> n == 1 ? -1 : n == 0 ? 0 : n - 1).isEmpty());
    }

    public void testAddedLineUsesHeadOffsetsAndMixedSelectionIsNotTruncated() {
        Document unified = doc("context\nold\nadded\n");
        Document head = doc("context\nadded\n");
        int start = unified.getLineStartOffset(2);
        int end = unified.getLineEndOffset(2);
        assertEquals(new TextRange(8, 13, 1, 0, 1, 5),
                EditorAskDiffSelection.rangeOnSide(unified, head, start, end, "added",
                        n -> n == 1 ? -1 : n == 0 ? 0 : n - 1).orElseThrow());
        assertTrue(EditorAskDiffSelection.rangeOnSide(unified, head, 0, end, "context\nold\nadded",
                n -> n == 1 ? -1 : n == 0 ? 0 : n - 1).isEmpty());
        assertTrue(EditorAskDiffSelection.rangeOnSide(unified, doc("context\nother\n"), start, end, "added",
                n -> n - 1).isEmpty());
    }

    public void testRealSplitViewerCapturesBaseAndHeadFromTheirOwnEditors() {
        var left = DiffContentFactory.getInstance().create("common\nremoved\n");
        var right = DiffContentFactory.getInstance().create("common\nreplacement\n");
        var viewer = viewer(new SimpleDiffRequest("A.java", left, right, "Base", "Head"));
        try {
            for (Side side : Side.values()) {
                var editor = viewer.getEditor(side);
                int start = editor.getDocument().getLineStartOffset(1);
                editor.getSelectionModel().setSelection(start, editor.getDocument().getLineEndOffset(1));
                var selected = EditorAskDiffSelection.capture(viewer, editor, left.getDocument(), right.getDocument());
                try {
                    assertEquals(side == Side.LEFT ? EditorAskDiffOrigin.BASE : EditorAskDiffOrigin.HEAD,
                            selected.side());
                    assertEquals(side == Side.LEFT ? "removed" : "replacement", selected.text());
                    assertEquals(1, selected.range().startLine());
                } finally {
                    selected.marker().dispose();
                }
            }
        } finally {
            Disposer.dispose(viewer);
        }
    }

    public void testCollapsedDeletedLineRestoresOnlyOnTheMatchingBaseRevision() throws Exception {
        var directory = FileUtil.createTempDirectory("drydock-qa-diff-history", "", true);
        var root = directory.toPath().toRealPath();
        var lifetime = Disposer.newDisposable(getTestRootDisposable(), "diff ask test");
        var properties = PropertiesComponent.getInstance(getProject());
        var collapsed = new EditorAskCollapseState(properties);
        String id = EditorAskRecord.newId();
        try (var model = new EditorAskUiModel(SwingUtilities::invokeLater, 0);
             var history = new EditorAskHistoryStore(root.resolve("state"))) {
            var historyInlays = new EditorAskInlayPresenter(getProject(), lifetime,
                    EditorAskEditorObserver.platformSources(), model, new EditorAskInlayPresenter.Source() {
                        @Override public Optional<EditorAskInlayPresenter.Location> locate(Path ignored) {
                            return Optional.empty();
                        }
                        @Override public void persistAnchor(String checkout, String exchange, JsonValue anchor) { }
                        @Override public void openSession(Project project, EditorAskRecord record) { }
                    }, Runnable::run, SwingUtilities::invokeLater, ZoneOffset.UTC, collapsed);
            var inline = new EditorAskInlinePresenter(lifetime, model, historyInlays, collapsed,
                    (draft, question) -> { throw new AssertionError("restoring history must not send a question"); });
            var factory = DiffContentFactory.getInstance();
            var base = factory.create("common\nremoved\n");
            var head = factory.create("common\nnew\n");
            var otherBase = factory.create("differ\nremoved\n");
            var record = new EditorAskRecord(id, 1, ManagedSessionId.newId(), "Old.java",
                    new TextRange(7, 14, 1, 0, 1, 7), "removed", "Why was this removed?", Instant.EPOCH,
                    EditorAskRecord.Status.AWAITING, null, null, null,
                    EditorAskDiffOrigin.BASE.atRevision(base.getDocument().getImmutableCharSequence()))
                    .answered("To remove the duplicate.", Instant.EPOCH);
            history.admit(root.toString(), record).get(5, TimeUnit.SECONDS);
            var followUp = new EditorAskRecord(EditorAskRecord.newId(), 2, record.owner(), record.relativeFile(),
                    record.range(), record.selectedText(), "Was the duplicate used anywhere?", Instant.EPOCH,
                    EditorAskRecord.Status.AWAITING, null, null, null, record.anchor())
                    .answered("Only the surviving copy had callers.", Instant.EPOCH);
            history.admit(root.toString(), followUp).get(5, TimeUnit.SECONDS);
            collapsed.set(List.of(id, followUp.id()), true);
            var exact = viewer(new SimpleDiffRequest("A.java", base, head, "Base", "Head"));
            var changed = viewer(new SimpleDiffRequest("A.java", otherBase, head, "Base", "Head"));
            try {
                var restored = new EditorAskCollapseState(properties);
                var source = new AskSource(root, root, "Old.java", "A.java", null);
                var setup = new EditorAskReviewSetup(checkoutIsItsOwnTopLevel(), history, model);
                new EditorAskReviewHistory(getProject(), exact, source, base.getDocument(), head.getDocument(),
                        setup, model, inline, restored, r -> { }, Runnable::run, (frozenRoot, frozenRecords) -> { });
                new EditorAskReviewHistory(getProject(), changed, source, otherBase.getDocument(), head.getDocument(),
                        setup, model, inline, restored, r -> { }, Runnable::run, (frozenRoot, frozenRecords) -> { });
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
                assertEquals("two saved turns restore as one gutter entry", 1L, askMarkers(exact.getEditor(Side.LEFT)));
                assertEquals(0L, askMarkers(exact.getEditor(Side.RIGHT)));
                assertEquals(0L, askMarkers(changed.getEditor(Side.LEFT)));
            } finally {
                Disposer.dispose(changed);
                Disposer.dispose(exact);
            }
        } finally {
            Disposer.dispose(lifetime);
            // No state escapes the light fixture's project PropertiesComponent.
            FileUtil.delete(directory);
        }
    }

    public void testASelectionPastTheSideDocumentsEndIsRefusedNotTruncated() {
        Document shown = doc("a\nb\nc");
        Document side = doc("q\na\nb");
        assertTrue("the last selected line would be one past the side's end",
                EditorAskDiffSelection.rangeOnSide(shown, side, 0, 5, "a\nb\nc", n -> n + 1).isEmpty());
        assertEquals("one line inside the side document still maps", new TextRange(2, 5, 1, 0, 2, 1),
                EditorAskDiffSelection.rangeOnSide(shown, side, 0, 3, "a\nb", n -> n + 1).orElseThrow());
        assertTrue("a first line past the side's last line is refused before any offset is read",
                EditorAskDiffSelection.rangeOnSide(shown, side, 4, 5, "c", n -> side.getLineCount()).isEmpty());
    }

    public void testALeadingMarkerOnAShownLineIsNotCopiedIntoTheSideColumn() {
        Document shown = doc("context\n+added line\n");
        Document side = doc("context\nadded line\n");
        assertEquals(0, EditorAskDiffSelection.linePrefix(shown, 0, side, 0));
        assertEquals(1, EditorAskDiffSelection.linePrefix(shown, 1, side, 1));
        assertEquals("a line that is not the side line's text is not mapped", -1,
                EditorAskDiffSelection.linePrefix(shown, 0, side, 1));
        int start = shown.getLineStartOffset(1) + 1 + 6; // "line" after the marker and "added "
        assertEquals(new TextRange(14, 18, 1, 6, 1, 10), EditorAskDiffSelection.rangeOnSide(shown, side, start,
                start + 4, "line", n -> n).orElseThrow());
        assertTrue("a selection that starts on the marker itself has no side column", EditorAskDiffSelection
                .rangeOnSide(shown, side, shown.getLineStartOffset(1), start + 4, "+added line", n -> n).isEmpty());
    }

    public void testRealUnifiedViewerPrefersHeadAndFallsBackToBaseOnChangedLines() throws Exception {
        var left = DiffContentFactory.getInstance().create("common\nremoved\ntail\n");
        var right = DiffContentFactory.getInstance().create("common\nadded\ntail\n");
        var viewer = unified(new SimpleDiffRequest("A.java", left, right, "Base", "Head"));
        try {
            var editor = viewer.getEditor();
            String shown = editor.getDocument().getText();

            var context = select(viewer, left, right, shown.indexOf("common"), "common".length());
            assertEquals("a context line prefers head", EditorAskDiffOrigin.HEAD, context.side());
            assertEquals(new TextRange(0, 6, 0, 0, 0, 6), context.range());

            var added = select(viewer, left, right, shown.indexOf("added") + 1, 4);
            assertEquals(EditorAskDiffOrigin.HEAD, added.side());
            assertEquals("dded", added.text());
            assertEquals("an added line keeps its own column", new TextRange(8, 12, 1, 1, 1, 5), added.range());

            var removed = select(viewer, left, right, shown.indexOf("removed"), "removed".length());
            assertEquals("a deleted line exists only in base", EditorAskDiffOrigin.BASE, removed.side());
            assertEquals(new TextRange(7, 14, 1, 0, 1, 7), removed.range());

            int mixedStart = shown.indexOf("removed");
            editor.getSelectionModel().setSelection(mixedStart, shown.indexOf("added") + "added".length());
            try {
                EditorAskDiffSelection.capture(viewer, editor, left.getDocument(), right.getDocument());
                fail("a selection spanning both sides must be refused");
            } catch (IllegalArgumentException expected) {
                assertEquals("Select a contiguous range from one side of the diff", expected.getMessage());
            }
        } finally {
            Disposer.dispose(viewer);
        }
    }

    public void testUnifiedViewerRestoresAHeadAskOnAnAddedLineAtItsColumn() throws Exception {
        var directory = FileUtil.createTempDirectory("drydock-qa-unified-history", "", true);
        var root = directory.toPath().toRealPath();
        var lifetime = Disposer.newDisposable(getTestRootDisposable(), "unified ask test");
        var properties = PropertiesComponent.getInstance(getProject());
        var collapsed = new EditorAskCollapseState(properties);
        try (var model = new EditorAskUiModel(SwingUtilities::invokeLater, 0);
             var history = new EditorAskHistoryStore(root.resolve("state"))) {
            var inline = new EditorAskInlinePresenter(lifetime, model, presenter(lifetime, model, collapsed), collapsed,
                    (draft, question) -> { throw new AssertionError("restoring history must not send a question"); });
            var factory = DiffContentFactory.getInstance();
            var base = factory.create("common\nremoved\ntail\n");
            var head = factory.create("common\nadded\ntail\n");
            var record = new EditorAskRecord(EditorAskRecord.newId(), 1, ManagedSessionId.newId(), "A.java",
                    new TextRange(8, 12, 1, 1, 1, 5), "dded", "Why add it?", Instant.EPOCH,
                    EditorAskRecord.Status.AWAITING, null, null, null,
                    EditorAskDiffOrigin.HEAD.atRevision(head.getDocument().getImmutableCharSequence()))
                    .answered("For the new caller.", Instant.EPOCH);
            history.admit(root.toString(), record).get(5, TimeUnit.SECONDS);
            collapsed.set(List.of(record.id()), true);
            var viewer = unified(new SimpleDiffRequest("A.java", base, head, "Base", "Head"));
            try {
                var setup = new EditorAskReviewSetup(checkoutIsItsOwnTopLevel(), history, model);
                new EditorAskReviewHistory(getProject(), viewer, new AskSource(root, root, "A.java", "A.java", null),
                        base.getDocument(), head.getDocument(), setup, model, inline,
                        new EditorAskCollapseState(properties), r -> { }, Runnable::run, (frozenRoot, frozenRecords) -> { });
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
                assertEquals("the saved head ask is placed on the unified added line", 1L,
                        askMarkers(viewer.getEditor()));
            } finally {
                collapsed.set(List.of(record.id()), false);
                Disposer.dispose(viewer);
            }
        } finally {
            Disposer.dispose(lifetime);
            FileUtil.delete(directory);
        }
    }

    public void testHunkViewersOfOneReviewShareOneVerifiedCheckoutResolution() throws Exception {
        var directory = FileUtil.createTempDirectory("drydock-qa-review-setup", "", true);
        var root = directory.toPath().toRealPath();
        var main = FileUtil.createTempDirectory("drydock-qa-review-main", "", true).toPath().toRealPath();
        AtomicInteger gitCalls = new AtomicInteger();
        AtomicReference<Optional<Path>> association = new AtomicReference<>(Optional.of(main));
        var resolver = new EditorAskCheckoutResolver(new EditorAskCheckoutResolver.GitProbe() {
            @Override public Optional<Path> topLevel(Path dir) {
                gitCalls.incrementAndGet();
                return Optional.of(dir);
            }
            @Override public Optional<Path> mainCheckout(Path topLevel) {
                gitCalls.incrementAndGet();
                return association.get();
            }
        });
        long[] now = {0};
        try (var model = new EditorAskUiModel(SwingUtilities::invokeLater, 0);
             var history = new EditorAskHistoryStore(root.resolve("state"))) {
            var setup = new EditorAskReviewSetup(resolver, history, model, () -> now[0]);
            var first = setup.checkout(root, "A.java").orElseThrow();
            assertEquals(root, first.checkout());
            assertEquals("the catalog root is git's main-checkout association, as for a live ask", main,
                    first.catalogRoot());
            assertFalse(first.topLevelIsCatalogRoot());
            int calls = gitCalls.get();
            assertEquals(first, setup.checkout(root, "A.java").orElseThrow());
            assertEquals("a second hunk viewer of the same file asks git nothing", calls, gitCalls.get());

            now[0] = EditorAskReviewSetup.REUSE_NANOS;
            association.set(Optional.empty());
            var later = setup.checkout(root, "A.java").orElseThrow();
            assertTrue("a later attach cycle resolves again", gitCalls.get() > calls);
            assertEquals(root, later.catalogRoot());
            assertTrue(later.topLevelIsCatalogRoot());
            assertTrue("a path outside the checkout is refused like a live ask",
                    setup.checkout(root, "../Other.java").isEmpty());

            Document document = doc("text\n");
            String digest = setup.digest(document, document.getImmutableCharSequence(), document.getModificationStamp());
            assertEquals(EditorAskDiffOrigin.documentDigest("text\n"), digest);
            assertSame("an unchanged document is not hashed again", digest, setup.digest(document,
                    document.getImmutableCharSequence(), document.getModificationStamp()));
        } finally {
            FileUtil.delete(directory);
            FileUtil.delete(main.toFile());
        }
    }

    private EditorAskInlayPresenter presenter(Disposable lifetime, EditorAskUiModel model,
                                              EditorAskCollapseState collapsed) {
        return new EditorAskInlayPresenter(getProject(), lifetime, EditorAskEditorObserver.platformSources(), model,
                new EditorAskInlayPresenter.Source() {
                    @Override public Optional<EditorAskInlayPresenter.Location> locate(Path ignored) {
                        return Optional.empty();
                    }
                    @Override public void persistAnchor(String checkout, String exchange, JsonValue anchor) { }
                    @Override public void openSession(Project project, EditorAskRecord record) { }
                }, Runnable::run, SwingUtilities::invokeLater, ZoneOffset.UTC, collapsed);
    }

    /** The review checkout of these fixtures is a plain directory standing for its own git top level. */
    private static EditorAskCheckoutResolver checkoutIsItsOwnTopLevel() {
        return new EditorAskCheckoutResolver(new EditorAskCheckoutResolver.GitProbe() {
            @Override public Optional<Path> topLevel(Path dir) { return Optional.of(dir); }
            @Override public Optional<Path> mainCheckout(Path topLevel) { return Optional.empty(); }
        });
    }

    private static EditorAskDiffSelection.Capture select(UnifiedDiffViewer viewer, DocumentContent left,
                                                         DocumentContent right, int start, int length) {
        viewer.getEditor().getSelectionModel().setSelection(start, start + length);
        var capture = EditorAskDiffSelection.capture(viewer, viewer.getEditor(), left.getDocument(),
                right.getDocument());
        capture.marker().dispose();
        return capture;
    }

    private DiffContext context() {
        return new DiffContext() {
            @Override public Project getProject() { return EditorAskDiffSelectionTest.this.getProject(); }
            @Override public boolean isWindowFocused() { return false; }
            @Override public boolean isFocusedInWindow() { return false; }
            @Override public void requestFocusInWindow() { }
        };
    }

    private SimpleDiffViewer viewer(SimpleDiffRequest request) {
        var viewer = new SimpleDiffViewer(context(), request);
        viewer.init();
        return viewer;
    }

    /** A unified viewer whose merged document is built: its rediff completes asynchronously. */
    private UnifiedDiffViewer unified(SimpleDiffRequest request) throws InterruptedException {
        var viewer = new UnifiedDiffViewer(context(), request);
        viewer.init();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (viewer.getEditor().getDocument().getTextLength() == 0 && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
            Thread.sleep(10);
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertTrue("the unified document was built", viewer.getEditor().getDocument().getTextLength() > 0);
        return viewer;
    }

    private static long askMarkers(Editor editor) {
        return Arrays.stream(editor.getMarkupModel().getAllHighlighters()).map(h -> h.getGutterIconRenderer())
                .filter(r -> r != null && "Show Ask Agent thread".equals(r.getTooltipText())).count();
    }

    private static Document doc(String text) {
        return EditorFactory.getInstance().createDocument(text);
    }
}
