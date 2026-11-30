package app.drydock.agent.api;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** A provider's transcript catalog + missing-conversation probe. */
public interface ConversationSource {

    List<Conversation> listConversations(Path workingDirectory);

    /** True if a transcript for {@code agentSessionId} exists on disk under {@code workingDirectory}. */
    boolean transcriptExists(Path workingDirectory, String agentSessionId);

    /** Blocking local-transcript scan; callers must keep it off the UI thread. */
    default Optional<ResumeCostEstimate> estimateResumeCost(Path workingDirectory, String agentSessionId) {
        return Optional.empty();
    }

    /**
     * The model the conversation last ran on, read from the transcript's
     * tail. The last model-bearing entry is the live truth: a resume or an
     * in-session {@code /model} switch lands in the transcript, so the
     * answer follows the conversation rather than any launch-time record
     * that can go stale. A bounded tail read, not the whole-file scan the
     * cost estimate does — this is refreshed for every visible session, so
     * its cost must stay flat regardless of transcript size. Sessions whose
     * model-bearing entries all sit older than the tail answer empty (the
     * badge hides), never a guess.
     */
    default Optional<String> lastModel(Path workingDirectory, String agentSessionId) {
        return Optional.empty();
    }

    record Conversation(String sessionId, String title, int messageCount, Instant lastModified) { }
}
