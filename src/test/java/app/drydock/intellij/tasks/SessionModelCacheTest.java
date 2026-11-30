package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PrLink;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SessionWorkspace;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SessionModelCacheTest {

    private static ManagedAgentSession session(String conversation, SessionStatus status) {
        return new ManagedAgentSession(ManagedSessionId.newId(), RepositoryId.newId(), "s",
                new AgentBinding(AgentKind.CLAUDE,
                        Optional.ofNullable(conversation), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp/s").toAbsolutePath(), Optional.empty(), false),
                status, Instant.EPOCH, Instant.EPOCH, Optional.empty(), PrLink.none(),
                false, Optional.empty(), false);
    }

    @Test
    void aStoppedSessionIsReadOnceAndReusedAcrossRefreshes() {
        SessionModelCache cache = new SessionModelCache();
        AtomicInteger reads = new AtomicInteger();
        ManagedAgentSession stopped = session("conv-1", SessionStatus.INACTIVE);

        cache.refresh(List.of(stopped), Set.of(), s -> {
            reads.incrementAndGet();
            return Optional.of("claude-opus-4-6");
        });
        cache.refresh(List.of(stopped), Set.of(), s -> {
            reads.incrementAndGet();
            return Optional.of("claude-opus-4-6");
        });

        assertEquals(1, reads.get(), "a stopped session's transcript does not change; the answer is reused");
        assertEquals(Optional.of("claude-opus-4-6"),
                cache.refresh(List.of(stopped), Set.of(), s -> Optional.of("ignored")).get(stopped.id()));
    }

    @Test
    void aRunningSessionIsReReadEveryRefreshBecauseItsTranscriptStillChanges() {
        SessionModelCache cache = new SessionModelCache();
        AtomicInteger reads = new AtomicInteger();
        ManagedAgentSession running = session("conv-1", SessionStatus.RUNNING);

        cache.refresh(List.of(running), Set.of(running.id()), s -> {
            reads.incrementAndGet();
            return Optional.of("claude-opus-4-6");
        });
        cache.refresh(List.of(running), Set.of(running.id()), s -> {
            reads.incrementAndGet();
            return Optional.of("claude-sonnet-4-6");
        });

        assertEquals(2, reads.get(), "an in-session model switch must land on the row");
        assertEquals(Optional.of("claude-sonnet-4-6"),
                cache.refresh(List.of(running), Set.of(running.id()), s -> Optional.of("claude-sonnet-4-6"))
                        .get(running.id()));
    }

    @Test
    void aChangedConversationIdReReadsEvenForAStoppedSession() {
        SessionModelCache cache = new SessionModelCache();
        ManagedAgentSession before = session("conv-1", SessionStatus.INACTIVE);
        cache.refresh(List.of(before), Set.of(), s -> Optional.of("claude-opus-4-6"));
        ManagedAgentSession relaunched = before.withAgentSessionId(Optional.of("conv-2"));

        Map<ManagedSessionId, Optional<String>> fresh =
                cache.refresh(List.of(relaunched), Set.of(), s -> Optional.of("claude-haiku-latest"));

        assertEquals(Optional.of("claude-haiku-latest"), fresh.get(relaunched.id()),
                "a relaunch with a fresh conversation must not show the old conversation's model");
    }

    @Test
    void aSessionWithNoConversationAndAFailedReadAnswerNothingAndRetry() {
        SessionModelCache cache = new SessionModelCache();
        ManagedAgentSession unlaunched = session(null, SessionStatus.INACTIVE);

        assertHasNoEntry(cache.refresh(List.of(unlaunched), Set.of(), s -> Optional.of("never")),
                "a session with no conversation has no transcript to read");

        ManagedAgentSession failing = session("conv-1", SessionStatus.INACTIVE);
        assertHasNoEntry(cache.refresh(List.of(failing), Set.of(), s -> {
            throw new RuntimeException("transcript unreadable");
        }), "a failed read answers nothing, never a guess");
        assertEquals(Optional.of("claude-opus-4-6"),
                cache.refresh(List.of(failing), Set.of(), s -> Optional.of("claude-opus-4-6")).get(failing.id()),
                "the failed read is retried on the next refresh");
    }

    private static void assertHasNoEntry(Map<ManagedSessionId, Optional<String>> map, String message) {
        assertEquals(0, map.size(), message);
    }
}
