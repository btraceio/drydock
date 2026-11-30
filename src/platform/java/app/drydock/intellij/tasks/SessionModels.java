package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentRegistry;
import app.drydock.agent.spi.AgentProvider;
import app.drydock.domain.ManagedAgentSession;

import java.util.Optional;

/**
 * The blocking probe behind a session row's model token: the provider's
 * transcript tail read, as the session's own facts name it. Executor work
 * only — the gather calls this on its background executor, never the EDT.
 *
 * <p>A session with no conversation id, a kind this build has no provider
 * for, or a transcript that names no model answers empty: the row hides the
 * token rather than guessing. An unsupported harness's placeholder kind
 * answers empty too — its transcript path never resolves, which is the
 * honest outcome for a session whose harness cannot even be named.</p>
 */
final class SessionModels {

    private SessionModels() {
    }

    /** The model {@code session}'s transcript last named; blocking, off the EDT only. */
    static Optional<String> probe(AgentRegistry registry, ManagedAgentSession session) {
        return session.agentSessionId().flatMap(id -> registry.provider(session.agentKind())
                .flatMap(AgentProvider::conversations)
                .flatMap(source -> source.lastModel(session.workingDirectory(), id)));
    }
}
