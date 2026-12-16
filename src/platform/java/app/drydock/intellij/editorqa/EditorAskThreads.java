package app.drydock.intellij.editorqa;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import com.intellij.openapi.editor.Editor;

import app.drydock.editorqa.EditorAskAnchor;
import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskRecord;

/** Saved conversations are grouped only when their validated code anchors refer to the same selection. */
final class EditorAskThreads {
    private static final Logger LOG = System.getLogger(EditorAskThreads.class.getName());
    /** Records already reported as unplaceable; bounded, oldest forgotten first. Guarded by itself. */
    private static final LinkedHashSet<String> REPORTED = new LinkedHashSet<>();
    private static final int MAX_REPORTED = 256;
    // Ordinary anchors are refreshed as a range tracks edits. Diff anchors are pinned to the exact revision.
    private record Key(String path, int start, int end, String text, EditorAskDiffOrigin side, String revision) { }

    @FunctionalInterface
    interface Active {
        boolean absorb(Editor editor, int start, int end, String path, EditorAskDiffOrigin side,
                       List<EditorAskRecord> records);
    }

    private EditorAskThreads() { }

    /** Whether any record of the thread is converted: the whole conversation is closed. */
    static boolean frozen(List<EditorAskRecord> records) {
        return records.stream().anyMatch(EditorAskRecord::converted);
    }

    /**
     * Whether asking about {@code path} at this selection and revision would
     * continue a conversation already converted to a review comment: a
     * converted record groups under the same thread key, and a closed
     * conversation takes no further turns. Pure.
     */
    static boolean convertedAt(List<EditorAskRecord> records, String path, int start, int end,
                               String selectedText, EditorAskDiffOrigin side, String digest) {
        Key key = new Key(path, start, end, selectedText, side, digest);
        for (var record : records) {
            if (!record.converted() || record.isTab()) {
                continue;
            }
            EditorAskDiffOrigin other = EditorAskDiffOrigin.fromJson(record.anchor()).orElse(null);
            String otherDigest = EditorAskDiffOrigin.reviewDocument(record.anchor()).orElse(null);
            if (other == null || otherDigest == null) {
                continue;
            }
            var range = record.range();
            if (new Key(record.relativeFile(), range.startOffset(), range.endOffset(), record.selectedText(),
                    other, otherDigest).equals(key)) {
                return true;
            }
        }
        return false;
    }

    static List<List<EditorAskRecord>> source(List<EditorAskUiModel.Row> rows, String checkout, String path) {
        Map<Key, List<EditorAskRecord>> threads = new LinkedHashMap<>();
        for (var row : rows) {
            EditorAskRecord record = row.record();
            if (path.equals(record.relativeFile()) && EditorAskDiffOrigin.fromJson(record.anchor()).isEmpty()) {
                EditorAskAnchor anchor = EditorAskAnchor.fromJson(record.anchor()).orElse(null);
                if (anchor != null && checkout.equals(anchor.checkoutRoot()) && path.equals(anchor.relativeFile())) {
                    var key = new Key(path, anchor.startOffset(), anchor.endOffset(), anchor.selectionFingerprint(),
                            null, anchor.documentDigest());
                    threads.computeIfAbsent(key, unused -> new ArrayList<>()).add(record);
                } else if (record.anchor() != null) {
                    reportUnplaceable(record, anchor == null ? "its saved anchor cannot be read"
                            : "its saved anchor names another checkout or file");
                }
            }
        }
        return List.copyOf(threads.values());
    }

    /**
     * A saved exchange with an anchor that cannot place it stays in the
     * history but shows no inline thread; say so once per exchange, so the
     * missing thread is diagnosable. Never logs the selected text.
     */
    static boolean reportUnplaceable(EditorAskRecord record, String why) {
        synchronized (REPORTED) {
            if (!REPORTED.add(record.id())) {
                return false;
            }
            if (REPORTED.size() > MAX_REPORTED) {
                REPORTED.removeFirst();
            }
        }
        LOG.log(Level.WARNING, "saved editor question " + record.id() + " in " + record.relativeFile()
                + " is not shown inline: " + why);
        return true;
    }

    static List<List<EditorAskRecord>> review(List<EditorAskUiModel.Row> rows, String basePath, String headPath,
                                               String baseDigest, String headDigest) {
        Map<Key, List<EditorAskRecord>> threads = new LinkedHashMap<>();
        for (var row : rows) {
            EditorAskRecord record = row.record();
            EditorAskDiffOrigin side = EditorAskDiffOrigin.fromJson(record.anchor()).orElse(null);
            String digest = EditorAskDiffOrigin.reviewDocument(record.anchor()).orElse(null);
            if (side != null && digest != null && (side == EditorAskDiffOrigin.BASE ? basePath : headPath)
                    .equals(record.relativeFile()) && digest.equals(side == EditorAskDiffOrigin.BASE ? baseDigest : headDigest)) {
                var range = record.range();
                var key = new Key(record.relativeFile(), range.startOffset(), range.endOffset(), record.selectedText(),
                        side, digest);
                threads.computeIfAbsent(key, unused -> new ArrayList<>()).add(record);
            }
        }
        return List.copyOf(threads.values());
    }
}
