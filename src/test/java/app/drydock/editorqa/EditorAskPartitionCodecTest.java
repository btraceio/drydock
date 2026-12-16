package app.drydock.editorqa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.ManagedSessionId;
import app.drydock.editorqa.EditorAskPartitionCodec.CorruptPartitionException;
import app.drydock.state.json.JsonParser;
import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonValue.JsonArray;
import app.drydock.state.json.JsonValue.JsonNumber;
import app.drydock.state.json.JsonValue.JsonObject;
import app.drydock.state.json.JsonValue.JsonString;
import app.drydock.state.json.JsonWriter;

class EditorAskPartitionCodecTest {

    static final String ROOT = "/work/repo";
    static final ManagedSessionId OWNER = ManagedSessionId.newId();

    static EditorAskRecord record(long seq, EditorAskRecord.Status status) {
        Instant asked = Instant.parse("2026-01-01T00:00:00Z");
        EditorAskRecord base = new EditorAskRecord(EditorAskRecord.newId(), seq, OWNER, "src/A.java",
                new EditorAskRecord.TextRange(3, 9, 0, 3, 1, 2), "sel\t\u00e9\uD83D\uDE00\n\"q\"", "why?", asked,
                EditorAskRecord.Status.ACCEPTED, null, null, null, null);
        return switch (status) {
            case ANSWERED -> base.answered("full \\ answer\nline", Instant.parse("2026-01-01T00:01:02.345Z"));
            case ACCEPTED -> base;
            default -> base.settled(status, status.isSettled() ? "because" : null).withAnchor(
                    JsonObject.empty().put("offset", JsonNumber.of(3)).put("digest", new JsonString("abc")));
        };
    }

    @Test
    void roundTripPreservesEveryField() throws Exception {
        List<EditorAskRecord> in = List.of(record(1, EditorAskRecord.Status.ANSWERED),
                record(2, EditorAskRecord.Status.AWAITING), record(5, EditorAskRecord.Status.FAILED_NOT_SENT));
        byte[] bytes = EditorAskPartitionCodec.encode(ROOT, 9, in, null);
        EditorAskPartitionCodec.Partition out = EditorAskPartitionCodec.decode(bytes, ROOT);
        assertEquals(in, out.records());
        assertEquals(9, out.lastSequence());
        assertEquals(Instant.parse("2026-01-01T00:01:02.345Z"), out.records().get(0).answeredAt());
        assertNull(out.records().get(0).anchor());
    }

    @Test
    void convertedRoundTripsAndOldPartitionsReadAsNotConverted() throws Exception {
        EditorAskRecord converted = record(1, EditorAskRecord.Status.ANSWERED).withConverted();
        List<EditorAskRecord> in = List.of(converted, record(2, EditorAskRecord.Status.ANSWERED));
        byte[] bytes = EditorAskPartitionCodec.encode(ROOT, 2, in, null);
        EditorAskPartitionCodec.Partition out = EditorAskPartitionCodec.decode(bytes, ROOT);
        assertEquals(in, out.records());
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertEquals(1, text.split("\"converted\"", -1).length - 1);

        // A partition written before the marker carried no converted field at all.
        String legacy = """
                {"version":2,"root":"%s","lastSequence":1,"records":[{"id":"%s","sequence":1,
                "owner":"%s","file":"src/A.java","range":{"startOffset":3,"endOffset":9,"startLine":0,
                "startColumn":3,"endLine":1,"endColumn":2},"selectedText":"x","question":"why?",
                "askedAt":"2026-01-01T00:00:00Z","status":"ANSWERED","answer":"yes",
                "answeredAt":"2026-01-01T00:00:01Z"}]}""".formatted(ROOT, EditorAskRecord.newId(), OWNER);
        EditorAskPartitionCodec.Partition old = EditorAskPartitionCodec.decode(legacy.getBytes(StandardCharsets.UTF_8), ROOT);
        assertFalse(old.records().get(0).converted());

        String broken = legacy.replace("\"status\":\"ANSWERED\"", "\"status\":\"ANSWERED\",\"converted\":\"yes\"");
        assertThrows(CorruptPartitionException.class,
                () -> EditorAskPartitionCodec.decode(broken.getBytes(StandardCharsets.UTF_8), ROOT));
    }

    @Test
    void tabRecordRoundTripsWithoutFileRangeOrSelection() throws Exception {
        EditorAskRecord tab = new EditorAskRecord(EditorAskRecord.newId(), 4, OWNER, null, null, null, "why?",
                Instant.parse("2026-01-01T00:00:00Z"), EditorAskRecord.Status.ANSWERED, null, "yes",
                Instant.parse("2026-01-01T00:00:01Z"), null);
        List<EditorAskRecord> in = List.of(tab, record(5, EditorAskRecord.Status.ACCEPTED));
        byte[] bytes = EditorAskPartitionCodec.encode(ROOT, 5, in, null);
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertEquals(1, text.split("\"selectedText\"", -1).length - 1);
        EditorAskPartitionCodec.Partition out = EditorAskPartitionCodec.decode(bytes, ROOT);
        assertEquals(in, out.records());
        assertNull(out.records().get(0).relativeFile());
        assertNull(out.records().get(0).range());
    }

    @Test
    void wrongRootIsRejected() {
        byte[] bytes = EditorAskPartitionCodec.encode(ROOT, 1, List.of(record(1, EditorAskRecord.Status.ACCEPTED)), null);
        assertThrows(CorruptPartitionException.class, () -> EditorAskPartitionCodec.decode(bytes, "/other"));
    }

    @Test
    void malformedAndWrongVersionAreRejected() {
        assertThrows(CorruptPartitionException.class,
                () -> EditorAskPartitionCodec.decode("{not json".getBytes(StandardCharsets.UTF_8), ROOT));
        assertThrows(CorruptPartitionException.class,
                () -> EditorAskPartitionCodec.decode(new byte[] {(byte) 0xC3, 0x28}, ROOT));
        String v3 = "{\"version\":3,\"root\":\"" + ROOT + "\",\"lastSequence\":0,\"records\":[]}";
        assertThrows(CorruptPartitionException.class,
                () -> EditorAskPartitionCodec.decode(v3.getBytes(StandardCharsets.UTF_8), ROOT));
        // version 1 still reads, without a binding
        String v1 = "{\"version\":1,\"root\":\"" + ROOT + "\",\"lastSequence\":0,\"records\":[]}";
        assertNull(assertDecode(v1.getBytes(StandardCharsets.UTF_8)).binding());
    }

    @Test
    void deepNestingIsRejectedNotOverflowed() {
        String deep = "[".repeat(5000) + "]".repeat(5000);
        assertThrows(CorruptPartitionException.class,
                () -> EditorAskPartitionCodec.decode(deep.getBytes(StandardCharsets.UTF_8), ROOT));
    }

    @Test
    void oversizeBytesAndRecordCountAreRejectedBeforeDecoding() {
        assertThrows(CorruptPartitionException.class, () -> EditorAskPartitionCodec.decode(
                new byte[(int) EditorAskLimits.MAX_PARTITION_BYTES + 1], ROOT));
        List<EditorAskRecord> many = new ArrayList<>();
        for (int i = 1; i <= EditorAskPartitionCodec.MAX_RECORDS; i++) {
            many.add(record(i, EditorAskRecord.Status.NO_ANSWER));
        }
        byte[] ok = EditorAskPartitionCodec.encode(ROOT, many.size(), many, null);
        assertEquals(EditorAskPartitionCodec.MAX_RECORDS, assertDecode(ok).records().size());
        many.add(record(many.size() + 1, EditorAskRecord.Status.NO_ANSWER));
        assertThrows(IllegalArgumentException.class, () -> EditorAskPartitionCodec.encode(ROOT, many.size(), many, null));
        // a hand-built file with one record too many is refused on read
        JsonObject doc = (JsonObject) JsonParser.parse(new String(ok, StandardCharsets.UTF_8));
        List<JsonValue> elements = new ArrayList<>(((JsonArray) doc.get("records")).elements());
        elements.add(elements.get(0));
        doc.put("records", JsonArray.of(elements));
        String over = JsonWriter.write(doc);
        assertThrows(CorruptPartitionException.class,
                () -> EditorAskPartitionCodec.decode(over.getBytes(StandardCharsets.UTF_8), ROOT));
    }

    @Test
    void invalidRecordFieldsAndOrderingAreRejected() {
        String text = new String(EditorAskPartitionCodec.encode(ROOT, 1,
                List.of(record(1, EditorAskRecord.Status.ACCEPTED)), null), StandardCharsets.UTF_8);
        assertThrows(CorruptPartitionException.class, () -> EditorAskPartitionCodec.decode(
                text.replace("\"status\": \"ACCEPTED\"", "\"status\": \"NOPE\"").getBytes(StandardCharsets.UTF_8), ROOT));
        assertThrows(CorruptPartitionException.class, () -> EditorAskPartitionCodec.decode(
                text.replace("\"lastSequence\": 1", "\"lastSequence\": 0").getBytes(StandardCharsets.UTF_8), ROOT));
        assertThrows(CorruptPartitionException.class, () -> EditorAskPartitionCodec.decode(
                text.replace("\"id\": \"editor-", "\"id\": \"EDITOR-").getBytes(StandardCharsets.UTF_8), ROOT));
    }

    private static EditorAskPartitionCodec.Partition assertDecode(byte[] bytes) {
        try {
            return EditorAskPartitionCodec.decode(bytes, ROOT);
        } catch (CorruptPartitionException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void bindingRoundTripsAndV1CarriesNone() {
        EditorAskRowBinding in = new EditorAskRowBinding(OWNER, AgentKind.PI, "pi-session-1");
        EditorAskPartitionCodec.Partition out = assertDecode(EditorAskPartitionCodec.encode(
                ROOT, 1, List.of(record(1, EditorAskRecord.Status.ACCEPTED)), in));
        assertEquals(in, out.binding());
        assertNull(assertDecode(EditorAskPartitionCodec.encode(
                ROOT, 1, List.of(record(1, EditorAskRecord.Status.ACCEPTED)), null)).binding());
    }

    @Test
    void malformedBindingIsRejected() {
        String owner = OWNER.toString();
        String badKind = "{\"version\":2,\"root\":\"" + ROOT + "\",\"lastSequence\":0,\"records\":[],"
                + "\"binding\":{\"owner\":\"" + owner + "\",\"kind\":\"NOPE\"}}";
        assertThrows(CorruptPartitionException.class,
                () -> EditorAskPartitionCodec.decode(badKind.getBytes(StandardCharsets.UTF_8), ROOT));
        String badOwner = "{\"version\":2,\"root\":\"" + ROOT + "\",\"lastSequence\":0,\"records\":[],"
                + "\"binding\":{\"owner\":\"not-a-uuid\"}}";
        assertThrows(CorruptPartitionException.class,
                () -> EditorAskPartitionCodec.decode(badOwner.getBytes(StandardCharsets.UTF_8), ROOT));
        String badConversation = "{\"version\":2,\"root\":\"" + ROOT + "\",\"lastSequence\":0,\"records\":[],"
                + "\"binding\":{\"owner\":\"" + owner + "\",\"conversation\":\"\"}}";
        assertThrows(CorruptPartitionException.class,
                () -> EditorAskPartitionCodec.decode(badConversation.getBytes(StandardCharsets.UTF_8), ROOT));
    }
}
