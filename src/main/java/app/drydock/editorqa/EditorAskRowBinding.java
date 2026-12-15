package app.drydock.editorqa;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.ManagedSessionId;

/**
 * The durable ask binding of one checkout's history partition: which row
 * identity owns the history, under which harness, and (once proven) which
 * provider conversation. A catalog-backed row carries the same facts in
 * the session catalog; this record is the transport-launched row's store —
 * a transport ask mints no catalog row, so the partition is the only
 * durable home its resume identity has.
 *
 * <p>{@code kind} and {@code conversation} may be null: a freshly minted
 * binding has neither until a launch proves them. {@code owner} is never
 * null. The record is validated at construction so no decode or update
 * path can hold an unbounded or control-bearing conversation id.</p>
 */
public record EditorAskRowBinding(ManagedSessionId owner, AgentKind kind, String conversation) {

    /** The stable owner identity of a transport-launched ask for {@code canonicalRoot}. */
    public static ManagedSessionId ephemeralOwner(String canonicalRoot) {
        return new ManagedSessionId(UUID.nameUUIDFromBytes(
                ("drydock-editor-qa:" + canonicalRoot).getBytes(StandardCharsets.UTF_8)));
    }

    public EditorAskRowBinding {
        Objects.requireNonNull(owner, "owner");
        if (conversation != null
                && (conversation.isBlank() || conversation.length() > 256
                        || conversation.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("invalid conversation id");
        }
    }

    /** {@code owner} with the binding's harness and conversation, for the coordinator's row mirror. */
    public Optional<AgentKind> harness() {
        return Optional.ofNullable(kind);
    }

    public Optional<String> provenConversation() {
        return Optional.ofNullable(conversation);
    }

    /** {@code this} with the proven conversation (and its harness) recorded; null-safe fields. */
    public EditorAskRowBinding withConversation(AgentKind provenKind, String provenConversation) {
        return new EditorAskRowBinding(owner, provenKind, provenConversation);
    }

    /** {@code this} with the harness changed; a harness change invalidates the proven conversation. */
    public EditorAskRowBinding withKind(AgentKind newKind) {
        return new EditorAskRowBinding(owner, newKind, null);
    }

    /** {@code this} with the context lost: the conversation is cleared, the harness kept. */
    public EditorAskRowBinding withoutConversation() {
        return new EditorAskRowBinding(owner, kind, null);
    }

    /**
     * {@code this} adopted by {@code newOwner}: the history's ownership
     * moves (adoption rewrites the records' owners to match) and the
     * conversation context starts fresh — the proven conversation belonged
     * to the previous owner's harness, and a different owner must never
     * resume it.
     */
    public EditorAskRowBinding adoptedBy(ManagedSessionId newOwner) {
        return new EditorAskRowBinding(newOwner, null, null);
    }
}
