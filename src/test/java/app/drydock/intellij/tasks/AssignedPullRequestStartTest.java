package app.drydock.intellij.tasks;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PullRequestTarget;
import app.drydock.domain.Repository;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.RepositorySettings;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionWorkspace;
import app.drydock.git.GhCliService.BranchPullRequest;
import app.drydock.git.GhCliService.PrInfo.PrLifecycle;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link AssignedPullRequestStart}: whose repository is read, and which read is the assignment. */
class AssignedPullRequestStartTest {

    private static final PullRequestTarget TARGET = PullRequestTarget.fromUrl("https://github.com/DataDog/r/pull/9");

    private static Repository repository(RepositoryId id, Path root) {
        return new Repository(id, root, root.getFileName().toString(), Instant.EPOCH, Instant.EPOCH,
                RepositorySettings.DEFAULT);
    }

    private static ManagedAgentSession session(RepositoryId repository) {
        return new ManagedAgentSession.Builder(ManagedSessionId.newId(), repository, "assigned",
                AgentBinding.unlaunched(AgentKind.CLAUDE, SessionMode.WRITES),
                SessionWorkspace.inRepository(Path.of("/work/own-fix").toAbsolutePath()), Instant.EPOCH).build();
    }

    private static BranchPullRequest pr(int number, Optional<String> url) {
        return new BranchPullRequest(number, PrLifecycle.OPEN, false, "feature/x", "title", url, false, Set.of());
    }

    @Test
    void theReadGoesToTheSessionsOwnRepositoryAndAGoneOneHasNoRoot() {
        RepositoryId own = RepositoryId.newId();
        RepositoryId other = RepositoryId.newId();
        ApplicationState state = ApplicationState.empty().withRepositories(List.of(
                repository(other, Path.of("/work/other").toAbsolutePath()), repository(own, Path.of("/work/own").toAbsolutePath())));
        assertEquals(Optional.of(Path.of("/work/own").toAbsolutePath()),
                AssignedPullRequestStart.repositoryRootOf(state, session(own)));
        assertEquals(Optional.empty(), AssignedPullRequestStart.repositoryRootOf(
                ApplicationState.empty().withRepositories(List.of(repository(other, Path.of("/work/other").toAbsolutePath()))),
                session(own)));
    }

    @Test
    void onlyThePageOfTheAssignedRepositoryAndNumberIsTheTarget() {
        assertTrue(AssignedPullRequestStart.isTarget(TARGET, pr(9, Optional.of("https://github.com/DataDog/r/pull/9"))));
        assertTrue(AssignedPullRequestStart.isTarget(TARGET, pr(9, Optional.of("https://github.com/datadog/R/pull/9"))),
                "GitHub owners and repositories compare without case");
        assertFalse(AssignedPullRequestStart.isTarget(TARGET, pr(9, Optional.of("https://github.com/fork/r/pull/9"))));
        assertFalse(AssignedPullRequestStart.isTarget(TARGET, pr(9, Optional.of("https://ghe.example/DataDog/r/pull/9"))));
        assertFalse(AssignedPullRequestStart.isTarget(TARGET, pr(10, Optional.of("https://github.com/DataDog/r/pull/10"))));
        assertFalse(AssignedPullRequestStart.isTarget(TARGET, pr(9, Optional.empty())), "no page, no identity");
        assertFalse(AssignedPullRequestStart.isTarget(TARGET, pr(9, Optional.of("not a url"))));
        assertTrue(AssignedPullRequestStart.refusal(TARGET, Optional.of(pr(9, Optional.empty()))).orElseThrow()
                .contains("belongs to another repository"));
    }
}
