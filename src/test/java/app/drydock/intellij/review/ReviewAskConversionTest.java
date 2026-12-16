package app.drydock.intellij.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.OptionalInt;

import org.junit.jupiter.api.Test;

import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskRecord;
import app.drydock.git.UnifiedDiff;
import app.drydock.intellij.review.ReviewTabModel.FileRow;
import app.drydock.intellij.review.ReviewTabModel.Snapshot;

/** The ask exchange's selection lines as review line keys: the conversion's pure anchor mapping. */
class ReviewAskConversionTest {

    private static final UnifiedDiff.FileDiff FILE = new UnifiedDiff.FileDiff("src/A.java", "modified", 0, 0,
            false, false, List.of(new UnifiedDiff.Hunk("@@ -1,3 +1,3 @@", List.of(
                    new UnifiedDiff.Line(UnifiedDiff.Line.Kind.CONTEXT, OptionalInt.of(1), OptionalInt.of(1), "a"),
                    new UnifiedDiff.Line(UnifiedDiff.Line.Kind.DEL, OptionalInt.of(2), OptionalInt.empty(), "b"),
                    new UnifiedDiff.Line(UnifiedDiff.Line.Kind.ADD, OptionalInt.empty(), OptionalInt.of(2), "c"),
                    new UnifiedDiff.Line(UnifiedDiff.Line.Kind.CONTEXT, OptionalInt.of(3), OptionalInt.of(3), "d")))));

    private static final Snapshot ROWS = new Snapshot(List.of(new FileRow("src/A.java", FILE,
            new ReviewTabModel.Mark(ReviewTabModel.Mark.Kind.UNREVIEWED, 0, java.util.Optional.empty()), List.of(),
            java.util.Optional.empty(), List.of(), List.of(), 0, 1)), 1, 0);

    private static EditorAskRecord.TextRange lines(int startLine, int endLine, int endColumn) {
        return new EditorAskRecord.TextRange(0, 1, startLine, 0, endLine, endColumn);
    }

    @Test
    void aHeadSelectionOnAnAddedLineAnchorsOnItsNewLine() {
        assertEquals("n2", ReviewTabProvider.gitRange(ROWS, "src/A.java", EditorAskDiffOrigin.HEAD,
                lines(1, 1, 5)).orElseThrow().startKey());
        assertEquals("n2", ReviewTabProvider.gitRange(ROWS, "src/A.java", EditorAskDiffOrigin.HEAD,
                lines(1, 1, 5)).orElseThrow().endKey());
    }

    @Test
    void aBaseSelectionOnARemovedLineAnchorsOnItsOldLine() {
        assertEquals("o2", ReviewTabProvider.gitRange(ROWS, "src/A.java", EditorAskDiffOrigin.BASE,
                lines(1, 1, 1)).orElseThrow().startKey());
    }

    @Test
    void aSelectionEndingAtALineStartCoversUpToTheLineBefore() {
        // Lines 1..1 (0-based) ending at the start of line 2: the span is line 2 (git) only, not line 3.
        assertEquals("n2", ReviewTabProvider.gitRange(ROWS, "src/A.java", EditorAskDiffOrigin.HEAD,
                lines(1, 2, 0)).orElseThrow().endKey());
    }

    @Test
    void aSelectionOutsideEveryHunkHasNoRange() {
        assertTrue(ReviewTabProvider.gitRange(ROWS, "src/A.java", EditorAskDiffOrigin.HEAD,
                lines(9, 9, 1)).isEmpty());
        assertTrue(ReviewTabProvider.gitRange(ROWS, "src/Other.java", EditorAskDiffOrigin.HEAD,
                lines(1, 1, 1)).isEmpty());
    }
}
