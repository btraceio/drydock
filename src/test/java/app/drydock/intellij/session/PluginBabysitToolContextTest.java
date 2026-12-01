package app.drydock.intellij.session;

import app.drydock.agent.api.AgentKind;
import app.drydock.app.ApplicationStateStore;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PullRequestTarget;
import app.drydock.domain.Repository;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.RepositorySettings;
import app.drydock.domain.SessionWorkspace;
import app.drydock.git.GhCiRerunService;
import app.drydock.git.GhCliService;
import app.drydock.git.GhCliService.BranchPullRequest;
import app.drydock.git.GhCliService.PrInfo.PrLifecycle;
import app.drydock.git.GitExecutableLocator;
import app.drydock.git.PrMonitorRead;
import app.drydock.git.WorktreeService;
import app.drydock.mcp.BabysitToolContext.PullRequestLookup;
import app.drydock.state.JsonApplicationStateRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PluginBabysitToolContext#openPullRequestOf} for a session with an
 * assigned PR, against a scripted by-number read over a real state store:
 * which repository is read, and which answers authorize a start. The read
 * rides the context's own single-thread executor, so a lookup that joined
 * it on that thread would never finish.
 */
class PluginBabysitToolContextTest {

    private static final PullRequestTarget TARGET = PullRequestTarget.fromUrl("https://github.com/o/r/pull/9");

    @TempDir
    Path base;

    private final RepositoryId own = RepositoryId.newId();
    private final RepositoryId other = RepositoryId.newId();
    private final ManagedSessionId caller = ManagedSessionId.newId();
    private final List<Path> readRoots = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private ApplicationStateStore store;
    private Path ownRoot;
    private Path otherRoot;

    @BeforeEach
    void setUp() {
        store = ApplicationStateStore.forRepository(new JsonApplicationStateRepository(base.resolve("state.json")));
        ownRoot = base.resolve("own");
        otherRoot = base.resolve("other");
    }

    @AfterEach
    void tearDown() {
        store.flush();
        executor.shutdownNow();
    }

    private void state(List<Repository> repositories, RepositoryId sessionRepository) {
        ManagedAgentSession session = new ManagedAgentSession.Builder(caller, sessionRepository, "assigned",
                new AgentBinding(AgentKind.CLAUDE, Optional.of("conv-1"), Optional.empty()),
                SessionWorkspace.inRepository(ownRoot), Instant.parse("2026-11-18T10:00:00Z")).build()
                .toBuilder().targetPullRequest(Optional.of(TARGET)).build();
        store.update(state -> state.withRepositories(repositories).withSessions(List.of(session)));
    }

    private void bothRepositories() {
        // The other repository first: picking the first one would be wrong.
        state(List.of(repository(other, otherRoot), repository(own, ownRoot)), own);
    }

    private static Repository repository(RepositoryId id, Path root) {
        return new Repository(id, root, root.getFileName().toString(), Instant.parse("2026-08-12T10:00:00Z"),
                Instant.parse("2026-08-12T10:00:00Z"), RepositorySettings.DEFAULT);
    }

    private static BranchPullRequest pr(PrLifecycle state, String head, String url) {
        return new BranchPullRequest(9, state, false, head, "title", Optional.of(url), false, Set.of());
    }

    private PullRequestLookup lookup(Supplier<Optional<BranchPullRequest>> answer) throws Exception {
        PluginBabysitToolContext context = new PluginBabysitToolContext(() -> store, executor, base, List::of,
                id -> Optional.empty(), new GhCliService(executor),
                new WorktreeService(new GitExecutableLocator(), executor), new GhCiRerunService(executor),
                new PrMonitorRead(executor),
                (root, repository, number) -> {
                    readRoots.add(root);
                    assertEquals(TARGET.number(), number);
                    return CompletableFuture.supplyAsync(answer, executor);
                });
        return context.openPullRequestOf(caller).get(10, TimeUnit.SECONDS);
    }

    private static String refusal(PullRequestLookup lookup) {
        return assertInstanceOf(PullRequestLookup.NotFound.class, lookup).reason();
    }

    @Test
    void theAssignedOpenPrIsReadInTheSessionsOwnRepositoryWithoutJoiningTheExecutor() throws Exception {
        bothRepositories();
        PullRequestLookup found = lookup(() -> Optional.of(pr(PrLifecycle.OPEN, "feature/x", TARGET.url())));
        assertEquals(new PullRequestLookup.Open(9, "feature/x"), found);
        assertEquals(List.of(ownRoot), readRoots);
    }

    @Test
    void aSessionWhoseRepositoryIsGoneIsRefusedWithoutARead() throws Exception {
        state(List.of(repository(other, otherRoot)), own);
        String reason = refusal(lookup(() -> Optional.of(pr(PrLifecycle.OPEN, "feature/x", TARGET.url()))));
        assertTrue(reason.contains("no longer known to Drydock"), reason);
        assertEquals(List.of(), readRoots);
    }

    @Test
    void anAssignedPrThatIsNotOpenIsRefused() throws Exception {
        bothRepositories();
        for (PrLifecycle state : List.of(PrLifecycle.MERGED, PrLifecycle.CLOSED, PrLifecycle.UNKNOWN)) {
            String reason = refusal(lookup(() -> Optional.of(pr(state, "feature/x", TARGET.url()))));
            assertTrue(reason.contains("not open"), reason);
        }
    }

    @Test
    void anOptionLikeHeadBranchNeverReachesARefspec() throws Exception {
        bothRepositories();
        String reason = refusal(lookup(() -> Optional.of(pr(PrLifecycle.OPEN, "-x", TARGET.url()))));
        assertTrue(reason.contains("refspec"), reason);
    }

    @Test
    void theSameNumberInAnotherRepositoryIsNotTheAssignment() throws Exception {
        bothRepositories();
        String reason = refusal(lookup(() -> Optional.of(pr(PrLifecycle.OPEN, "feature/x",
                "https://github.com/someone-else/r/pull/9"))));
        assertTrue(reason.contains("belongs to another repository"), reason);
        assertTrue(reason.contains(TARGET.url()), reason);
    }

    @Test
    void anUnreadableOrFailedReadIsRefused() throws Exception {
        bothRepositories();
        assertTrue(refusal(lookup(Optional::empty)).contains("could not be read"));
        assertTrue(refusal(lookup(() -> {
            throw new IllegalStateException("gh failed");
        })).contains("could not be read"));
    }
}
