package app.drydock.editorqa;

import java.util.Objects;
import java.util.Optional;

import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonValue.JsonObject;
import app.drydock.state.json.JsonValue.JsonString;

/** The revision side of a frozen review selection, never a restorable source-editor anchor. */
public enum EditorAskDiffOrigin {
    BASE("base"), HEAD("head");

    private final String wireName;

    EditorAskDiffOrigin(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public JsonValue toJson() {
        return JsonObject.empty().put("reviewSide", new JsonString(wireName));
    }

    /** Only a matching revision may restore a diff inlay; the prompt still reads just the side. */
    public JsonValue atRevision(CharSequence content) {
        return ((JsonObject) toJson()).put("reviewDocument", new JsonString(documentDigest(content)));
    }

    public static String documentDigest(CharSequence content) {
        return EditorAskAnchor.sha256Hex(content);
    }

    public static Optional<String> reviewDocument(JsonValue value) {
        return value instanceof JsonObject o && o.get("reviewDocument") instanceof JsonString digest
                ? Optional.of(digest.value()) : Optional.empty();
    }

    public static Optional<EditorAskDiffOrigin> fromJson(JsonValue value) {
        return value instanceof JsonObject o && o.get("reviewSide") instanceof JsonString side
                ? fromWireName(side.value()) : Optional.empty();
    }

    static Optional<EditorAskDiffOrigin> fromWireName(String name) {
        return switch (Objects.requireNonNull(name)) {
            case "base" -> Optional.of(BASE);
            case "head" -> Optional.of(HEAD);
            default -> Optional.empty();
        };
    }
}
