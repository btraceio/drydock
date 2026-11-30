package app.drydock.intellij.editorqa;

import java.util.Optional;
import java.util.function.IntUnaryOperator;

import com.intellij.diff.FrameDiffTool;
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer;
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer;
import com.intellij.diff.util.Side;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.RangeMarker;

import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskLimits;
import app.drydock.editorqa.EditorAskRecord.TextRange;

/** Separates the displayed anchor from the exact side and coordinates an agent is asked about. */
final class EditorAskDiffSelection {

    record Capture(EditorAskDiffOrigin side, TextRange range, String text, RangeMarker marker,
                   CharSequence sourceContent) { }

    private EditorAskDiffSelection() { }

    static Capture capture(FrameDiffTool.DiffViewer viewer, Editor editor, Document left, Document right) {
        var selection = editor.getSelectionModel();
        if (!selection.hasSelection()) {
            throw new IllegalArgumentException("Select the code to ask about");
        }
        int start = selection.getSelectionStart();
        int end = selection.getSelectionEnd();
        if (end - start > EditorAskLimits.MAX_SELECTION_BYTES) {
            throw new IllegalArgumentException("The selection is longer than "
                    + EditorAskLimits.MAX_SELECTION_BYTES / 1024 + " KiB");
        }
        Document visible = editor.getDocument();
        String text = EditorAskLimits.checkSelection(visible.getImmutableCharSequence().subSequence(start, end).toString());
        EditorAskDiffOrigin origin;
        Optional<TextRange> range;
        if (viewer instanceof TwosideTextDiffViewer split && split.getEditor(Side.LEFT) == editor) {
            origin = EditorAskDiffOrigin.BASE;
            range = rangeOnSide(visible, left, start, end, text, line -> line);
        } else if (viewer instanceof TwosideTextDiffViewer split && split.getEditor(Side.RIGHT) == editor) {
            origin = EditorAskDiffOrigin.HEAD;
            range = rangeOnSide(visible, right, start, end, text, line -> line);
        } else if (viewer instanceof UnifiedDiffViewer unified && unified.getEditor() == editor) {
            // Context lines map to both sides. Prefer head, but accept base when only it contains
            // the exact span. Never silently include hidden lines or truncate a mixed selection.
            range = rangeOnSide(visible, right, start, end, text,
                    line -> unified.transferLineFromOnesideStrict(Side.RIGHT, line));
            origin = range.isPresent() ? EditorAskDiffOrigin.HEAD : EditorAskDiffOrigin.BASE;
            if (range.isEmpty()) {
                range = rangeOnSide(visible, left, start, end, text,
                        line -> unified.transferLineFromOnesideStrict(Side.LEFT, line));
            }
        } else {
            throw new IllegalArgumentException("This diff layout does not support Ask Agent");
        }
        TextRange source = range.orElseThrow(() -> new IllegalArgumentException(
                "Select a contiguous range from one side of the diff"));
        RangeMarker marker = visible.createRangeMarker(start, end);
        marker.setGreedyToLeft(false);
        marker.setGreedyToRight(false);
        Document side = origin == EditorAskDiffOrigin.BASE ? left : right;
        return new Capture(origin, source, text, marker, side.getImmutableCharSequence());
    }

    /** Uses the last included character, so a selection ending at the next line's start stays on its side. */
    static Optional<TextRange> rangeOnSide(Document visible, Document side, int start, int end, String text,
                                          IntUnaryOperator toSide) {
        if (side == null || end <= start) {
            return Optional.empty();
        }
        int first = visible.getLineNumber(start);
        int last = visible.getLineNumber(end - 1);
        int sideFirst = toSide.applyAsInt(first);
        if (sideFirst < 0 || last - first >= side.getLineCount() - sideFirst) {
            return Optional.empty();
        }
        for (int line = first + 1; line <= last; line++) {
            if (toSide.applyAsInt(line) != sideFirst + line - first) {
                return Optional.empty();
            }
        }
        int prefix = linePrefix(visible, first, side, sideFirst);
        int column = start - visible.getLineStartOffset(first) - prefix;
        if (prefix < 0 || column < 0) {
            return Optional.empty();
        }
        int sideStart = side.getLineStartOffset(sideFirst) + column;
        int sideEnd = sideStart + text.length();
        if (sideStart > side.getLineEndOffset(sideFirst) || sideEnd > side.getTextLength()
                || !text.contentEquals(side.getImmutableCharSequence().subSequence(sideStart, sideEnd))) {
            return Optional.empty();
        }
        int sideEndLine = side.getLineNumber(sideEnd);
        return Optional.of(new TextRange(sideStart, sideEnd, sideFirst,
                sideStart - side.getLineStartOffset(sideFirst), sideEndLine,
                sideEnd - side.getLineStartOffset(sideEndLine)));
    }

    /**
     * How many leading characters a viewer line carries before the text of the side line it shows:
     * zero when the two lines are identical, the length of a leading change marker when the viewer
     * decorates the line with one, and -1 when the side line is not the tail of the viewer line (the
     * mapping is wrong, so no column may be copied across).
     */
    static int linePrefix(Document visible, int visibleLine, Document side, int sideLine) {
        if (visibleLine < 0 || visibleLine >= visible.getLineCount() || sideLine < 0 || sideLine >= side.getLineCount()) {
            return -1;
        }
        CharSequence shown = visible.getImmutableCharSequence();
        CharSequence own = side.getImmutableCharSequence();
        int shownStart = visible.getLineStartOffset(visibleLine);
        int shownEnd = visible.getLineEndOffset(visibleLine);
        int ownStart = side.getLineStartOffset(sideLine);
        int ownEnd = side.getLineEndOffset(sideLine);
        int prefix = (shownEnd - shownStart) - (ownEnd - ownStart);
        if (prefix < 0) {
            return -1;
        }
        for (int i = 0; i < ownEnd - ownStart; i++) {
            if (shown.charAt(shownStart + prefix + i) != own.charAt(ownStart + i)) {
                return -1;
            }
        }
        return prefix;
    }
}
