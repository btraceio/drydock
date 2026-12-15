package app.drydock.intellij.review;

import app.drydock.agent.api.AgentKind;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionWorkspace;
import app.drydock.domain.PullRequestTarget;
import app.drydock.git.GhCliService.OpenPullRequest;
import app.drydock.intellij.tasks.PullRequestReview;
import app.drydock.review.ReviewIntent;
import app.drydock.review.ReviewScope;
import app.drydock.review.tour.ReviewTour;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The open paths of {@link ReviewTabOpener} over fakes: the placeholder
 * before any platform call (AC18), the dedicated Review window's content
 * created by its pinned id (T8), and the link session carried into the mint (Q7).
 * The gutter path ({@code openFinding}) adds the pending-target seam: the
 * target is recorded on the project before activation, so it works with
 * no content in sight, and an ordinary open records nothing.
 */
class ReviewTabOpenerTest {

    /** Records every call of the open paths, in order. */
    private final List<String> calls = new ArrayList<>();

    private final ManagedAgentSession link = session();

    @Test
    void thePlaceholderRunsBeforeTheFirstPlatformCallOfTheOpenPath() {
        opener(scopeSource()).openIn(project("/repo"), Optional.of(link));

        // The placeholder is the first record of the whole open path after
        // the document save; the first window call (the activation) comes
        // after it — the click visibly does something before any
        // background work lands on a platform call (AC18).
        assertTrue(calls.indexOf("placeholder: Loading review…") >= 0, calls::toString);
        assertTrue(calls.indexOf("placeholder: Loading review…")
                        < calls.indexOf("startLiveReview"),
                calls::toString);
    }

    @Test
    void theOpenPathSavesThenShowsProgressThenMintsThenActivatesTheDedicatedWindow() {
        opener(scopeSource()).openIn(project("/repo"), Optional.of(link));

        // The dedicated window has one content, so activation is the
        // whole selection — no tool-window resolution and no
        // ChangesViewContentManager call remain on the path (T7/T8).
        assertEquals(List.of(
                "saveDocuments",
                "placeholder: Loading review…",
                "resolve: " + dir("/repo") + " link=" + link.id(),
                "hasData: scope-1",
                "startLiveReview",
                "openWorkbench",
                "reloadTab"), calls);
    }

    @Test
    void theOpenPathCarriesTheLinkSessionIntoTheMint() {
        opener(scopeSource()).openIn(project("/repo"), Optional.of(link));

        // The mint the open path triggers is bound to the link session and
        // resolves the project's own checkout (Q7, AC18).
        assertEquals(List.of(
                "saveDocuments",
                "placeholder: Loading review…",
                "resolve: " + dir("/repo") + " link=" + link.id(),
                "hasData: scope-1",
                "startLiveReview",
                "openWorkbench",
                "reloadTab"), calls);
    }

    @Test
    void aDirectOpenMintsTheScopeUnbound() {
        opener(scopeSource()).openIn(project("/repo"), Optional.empty());

        assertEquals(List.of(
                "saveDocuments",
                "placeholder: Loading review…",
                "resolve: " + dir("/repo") + " link=<unbound>",
                "hasData: scope-1",
                "startLiveReview",
                "openWorkbench",
                "reloadTab"), calls);
    }

    @Test
    void aFailedMintStillOpensTheWindow() {
        ReviewTabOpener opener = new ReviewTabOpener(
                host(),
                (checkout, linkSession) -> {
                    calls.add("resolve: " + checkout + " link=" + linkSession.map(s -> s.id().toString())
                            .orElse("<unbound>"));
                    return CompletableFuture.failedFuture(new IllegalStateException("not a git checkout"));
                },
                recordingLoading(), preparations(true));

        opener.openIn(project("/repo"), Optional.of(link));

        // The open is not lost with the mint: the window opens and its own
        // load path shows the failure in its own states (AC22).
        assertEquals(List.of(
                "saveDocuments",
                "placeholder: Loading review…",
                "resolve: " + dir("/repo") + " link=" + link.id(),
                "startLiveReview",
                "openWorkbench",
                "reloadTab"), calls);
    }

    @Test
    void aReviewStartsExactScopeIsRecordedBeforeTheContentAndShownInsteadOfAMint() {
        Project project = project("/repo");
        ReviewScope started = scope();

        opener(scopeSource()).openScopeIn(project, started);

        // No mint and no offer: the scope is the session's own. Recorded before the content exists,
        // so new content's first load and a live content's switch show the same scope.
        assertEquals(List.of(
                "saveDocuments",
                "record: " + started,
                "startLiveReview",
                "openWorkbench",
                "showScope: scope-1"), calls);
        assertEquals(Optional.of(started), ReviewTabOpener.requestedScope(project));
    }

    @Test
    void aSessionInAnotherCheckoutIsReviewedInItsOwnCheckoutAndItsScopeIsShown() {
        // A worktree review session whose console is a tab in the main window: the window's base path
        // is the main checkout, but the agent posts into the worktree's scope.
        ManagedAgentSession worktreeSession = new ManagedAgentSession.Builder(ManagedSessionId.newId(),
                RepositoryId.newId(), "Review", AgentBinding.unlaunched(AgentKind.CLAUDE, SessionMode.WRITES),
                SessionWorkspace.inRepository(Path.of("/repo/.worktrees/feature").toAbsolutePath()), Instant.EPOCH).build();
        Project main = project("/repo");

        opener(scopeSource()).openIn(main, Optional.of(worktreeSession), false);

        assertEquals(List.of(
                "saveDocuments",
                "placeholder: Loading review…",
                "resolve: " + Path.of("/repo/.worktrees/feature").toAbsolutePath() + " link=" + worktreeSession.id(),
                "hasData: scope-1",
                "record: " + ReviewTabOpener.requestedScope(main).orElseThrow(),
                "startLiveReview",
                "openWorkbench",
                "showScope: scope-1"), calls);
        assertEquals("scope-1", ReviewTabOpener.requestedScope(main).orElseThrow().id(),
                "recorded, so the window's load adopts the worktree's scope instead of its own checkout's");
    }

    @Test
    void theReviewedCheckoutIsTheLocalSessionsOwnElseTheWindows() {
        Project main = project("/repo");
        ManagedAgentSession worktreeSession = new ManagedAgentSession.Builder(ManagedSessionId.newId(),
                RepositoryId.newId(), "Review", AgentBinding.unlaunched(AgentKind.CLAUDE, SessionMode.WRITES),
                SessionWorkspace.inRepository(Path.of("/repo/.worktrees/feature").toAbsolutePath()), Instant.EPOCH).build();

        assertEquals(Path.of("/repo/.worktrees/feature").toAbsolutePath(), ReviewTabOpener.reviewedCheckout(main,
                Optional.of(worktreeSession)));
        assertEquals(Path.of(dir("/repo")), ReviewTabOpener.reviewedCheckout(main, Optional.empty()));
    }

    @Test
    void anOrdinaryOpenRecordsNoRequestedScope() {
        Project project = project("/repo");
        opener(scopeSource()).openIn(project, Optional.of(link));

        assertEquals(Optional.empty(), ReviewTabOpener.requestedScope(project));
        assertFalse(calls.stream().anyMatch(call -> call.startsWith("showScope")), calls::toString);
    }

    @Test
    void theChangesLinkSavesBeforeAnyBackgroundWorkAndReRunsTheDiffAfterActivatingTheWindow() {
        opener(scopeSource()).openIn(project("/repo"), Optional.of(link));

        // Q9: the save is the first call, before the placeholder fronts the
        // background mint; the reload comes only once the window is active.
        assertEquals("saveDocuments", calls.get(0), calls::toString);
        assertTrue(calls.indexOf("saveDocuments") < calls.indexOf("resolve: " + dir("/repo") + " link=" + link.id()),
                calls::toString);
        assertEquals("reloadTab", calls.get(calls.size() - 1), calls::toString);
        assertTrue(calls.indexOf("startLiveReview") < calls.indexOf("openWorkbench"), calls::toString);
        assertTrue(calls.indexOf("openWorkbench") < calls.indexOf("reloadTab"), calls::toString);
    }

    @Test
    void aDisposedProjectOpensNothing() {
        opener(scopeSource()).openIn(disposedProject("/repo"), Optional.of(link));

        assertTrue(calls.isEmpty(), calls::toString);
    }

    // ---- the gutter path: the pending-target seam (AC5, T8) --------------

    /**
     * The gutter click records its target on the project <em>before</em> the
     * window's content is created — with no Review content in existence,
     * because that step is what lazily creates it (T7's factory). The recorded
     * target survives for the consumer and is spent exactly once.
     */
    @Test
    void openFindingRecordsTheTargetBeforeActivationAndWithoutAnyContent() {
        Project project = project("/repo");
        opener(scopeSource()).openFindingIn(project, "a.txt", "f1");

        ReviewTabOpener.FindingTarget target = new ReviewTabOpener.FindingTarget("a.txt", "f1");
        // Recorded before the activation, in the same call order the
        // window's lazy content could observe.
        assertTrue(calls.indexOf("record: " + target) >= 0, calls::toString);
        assertTrue(calls.indexOf("record: " + target)
                        < calls.indexOf("startLiveReview"),
                calls::toString);
        // The open path itself is the unbound one — the gutter click has no
        // link session — and keeps the Changes-link ordering (Q9, AC18):
        // the target is recorded first, with no content in sight, then the
        // save, the placeholder, the mint and the activation follow.
        assertEquals(List.of(
                "record: " + target,
                "saveDocuments",
                "placeholder: Loading review…",
                "resolve: " + dir("/repo") + " link=<unbound>",
                "hasData: scope-1",
                "startLiveReview",
                "openWorkbench",
                "reloadTab"), calls);
        // The seam: still recorded (the content never existed to consume
        // it), peekable, and spent exactly once by the take.
        assertEquals(Optional.of(target), ReviewTabOpener.pendingFinding(project));
        assertEquals(Optional.of(target), ReviewTabOpener.takePendingFinding(project));
        assertTrue(ReviewTabOpener.takePendingFinding(project).isEmpty(), "the take is once, only once");
        assertTrue(ReviewTabOpener.pendingFinding(project).isEmpty(), "the take cleared the record");
    }

    /** A malformed gutter target records nothing — but the window still opens. */
    @Test
    void openFindingWithAMalformedTargetRecordsNothingAndStillOpens() {
        opener(scopeSource()).openFindingIn(project("/repo"), "  ", "f1");

        assertTrue(calls.stream().noneMatch(call -> call.startsWith("record: ")), calls::toString);
        assertEquals(List.of(
                "saveDocuments",
                "placeholder: Loading review…",
                "resolve: " + dir("/repo") + " link=<unbound>",
                "hasData: scope-1",
                "startLiveReview",
                "openWorkbench",
                "reloadTab"), calls);
    }

    /** The ordinary Changes link records no target: no navigation, just the open. */
    @Test
    void anOrdinaryOpenRecordsNoPendingTarget() {
        Project project = project("/repo");
        opener(scopeSource()).openIn(project, Optional.of(link));

        assertTrue(calls.stream().noneMatch(call -> call.startsWith("record: ")), calls::toString);
        assertTrue(ReviewTabOpener.pendingFinding(project).isEmpty());
    }

    /**
     * The seam's own semantics, independent of any open path: a later
     * record overwrites an earlier one (the latest navigation is the one
     * that counts), the peek never consumes, and the take gets the
     * recorded target and clears it in one step — spent exactly once.
     */
    @Test
    void thePendingTargetOverwritesAndIsGotAndClearedOnce() {
        Project project = project("/repo");
        ReviewTabOpener.FindingTarget first = new ReviewTabOpener.FindingTarget("a.txt", "f1");
        ReviewTabOpener.FindingTarget second = new ReviewTabOpener.FindingTarget("b.txt", "f2");

        ReviewTabOpener.recordPendingFinding(project, first);
        ReviewTabOpener.recordPendingFinding(project, second);
        assertEquals(Optional.of(second), ReviewTabOpener.pendingFinding(project),
                "the latest record is the one that counts");
        assertEquals(Optional.of(second), ReviewTabOpener.takePendingFinding(project),
                "the take gets and clears in one step");
        assertTrue(ReviewTabOpener.pendingFinding(project).isEmpty(), "the take cleared the record");
        assertTrue(ReviewTabOpener.takePendingFinding(project).isEmpty(), "the take is once, only once");
        assertTrue(ReviewTabOpener.pendingFinding(project).isEmpty());
    }

    /**
     * The same concurrent shape the tree's TreeState carries: when several
     * consumers take the recorded target at the same instant, exactly one
     * of them gets it — the record/peek/take contract the T9 consumer and
     * the public opener rely on, held per project for every interleaving.
     * The takers spin-start on a flag so they enter the take as
     * simultaneously as the JVM allows.
     */
    @Test
    void concurrentTakersSpendThePendingTargetAtMostOnce() throws Exception {
        Project project = concurrentProject("/repo");
        int takers = 4;
        int rounds = 500;
        ExecutorService pool = Executors.newFixedThreadPool(takers);
        try {
            for (int round = 0; round < rounds; round++) {
                ReviewTabOpener.FindingTarget target =
                        new ReviewTabOpener.FindingTarget("a.txt", "f" + round);
                ReviewTabOpener.recordPendingFinding(project, target);

                AtomicBoolean go = new AtomicBoolean();
                CountDownLatch ready = new CountDownLatch(takers);
                List<Future<Boolean>> races = new ArrayList<>();
                for (int taker = 0; taker < takers; taker++) {
                    races.add(pool.submit(() -> {
                        ready.countDown();
                        while (!go.get()) {
                            Thread.onSpinWait(); // enter the take as one instant
                        }
                        return ReviewTabOpener.takePendingFinding(project).isPresent();
                    }));
                }
                ready.await(20, TimeUnit.SECONDS);
                go.set(true);

                int spent = 0;
                for (Future<Boolean> race : races) {
                    spent += race.get(20, TimeUnit.SECONDS) ? 1 : 0;
                }
                assertTrue(spent <= 1,
                        "round " + round + " spent its target " + spent + " times");
            }
            assertTrue(ReviewTabOpener.takePendingFinding(project).isEmpty(),
                    "nothing is left after the rounds");
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- the review intent carried to the start (INV-20, AC-15) -------------

    private static final RepositoryId REPO = RepositoryId.newId();
    private static final PullRequestTarget PR = new PullRequestTarget("github.com/acme/app", 7);

    private static ReviewIntent prIntent(Path checkout) {
        return PullRequestReview.pullRequestIntent(REPO, checkout, PR);
    }

    private static ReviewIntent resolve(Optional<ReviewIntent> recorded, Path checkout, ReviewTabOpener.ReviewStart start) {
        return ReviewTabOpener.resolveIntent(recorded, checkout, start, ReviewIntent.Origin.WORKBENCH,
                () -> Optional.of(REPO));
    }

    /**
     * A PR row's explicit PR survives to the start, with the kind the start asks for, and ignores
     * incidental metadata. The origin is the workbench's: with the row's origin kept, a workbench
     * Run on the review session already running there only focused it and sent nothing.
     */
    @Test
    void theRecordedPullRequestReachesTheStartAsThePullRequestIntent() {
        ReviewIntent resolved = resolve(Optional.of(prIntent(Path.of("/wt/pr-7"))), Path.of("/wt/pr-7"),
                ReviewTabOpener.ReviewStart.SECTIONS);

        assertEquals(Optional.of(PR), resolved.pullRequestTarget());
        assertEquals(ReviewIntent.Origin.WORKBENCH, resolved.origin());
        assertEquals(ReviewTour.Kind.SECTIONS, resolved.kind());
        assertEquals(new ReviewIntent.Local(Path.of("/wt/pr-7")), resolved.checkout());
    }

    /** A start that is not the workbench's (the empty-review offer) carries its own origin over the PR row's too. */
    @Test
    void theStartsOwnOriginReplacesTheRecordedPullRequestRowOrigin() {
        ReviewIntent resolved = ReviewTabOpener.resolveIntent(Optional.of(prIntent(Path.of("/wt/pr-7"))),
                Path.of("/wt/pr-7"), ReviewTabOpener.ReviewStart.TOUR, ReviewIntent.Origin.LOCAL_TREE,
                () -> Optional.of(REPO));

        assertEquals(Optional.of(PR), resolved.pullRequestTarget());
        assertEquals(ReviewIntent.Origin.LOCAL_TREE, resolved.origin());
    }

    /** A URL review keeps its origin: the launch re-verifies the URL's PR from it. */
    @Test
    void aRecordedUrlReviewKeepsItsOrigin() {
        ReviewIntent url = ReviewIntent.pullRequest(REPO, new ReviewIntent.Local(Path.of("/wt/pr-7")),
                Optional.empty(), PR, ReviewIntent.Origin.PULL_REQUEST_URL, ReviewTour.Kind.TOUR);

        ReviewIntent resolved = resolve(Optional.of(url), Path.of("/wt/pr-7"), ReviewTabOpener.ReviewStart.SECTIONS);

        assertEquals(Optional.of(PR), resolved.pullRequestTarget());
        assertEquals(ReviewIntent.Origin.PULL_REQUEST_URL, resolved.origin());
        assertEquals(ReviewTour.Kind.SECTIONS, resolved.kind());
    }

    /** Missing context is explicit local changes, even in a checkout named pr-N whose scope carries a PR. */
    @Test
    void missingContextIsExplicitLocalWhateverTheCheckoutOrScopeSays() {
        ReviewScope incidental = new ReviewScope("scope-pr", ReviewScope.Kind.WORKTREE, Path.of("/wt/pr-7"),
                Optional.empty(), "main", "head", Optional.empty(), Optional.empty(), Optional.empty());
        assertEquals(incidental.diffRoot(), Path.of("/wt/pr-7"));

        ReviewIntent resolved = resolve(Optional.empty(), incidental.diffRoot(), ReviewTabOpener.ReviewStart.TOUR);

        assertEquals(ReviewIntent.LocalChanges.INSTANCE, resolved.target());
        assertEquals(Optional.empty(), resolved.pullRequestTarget());
        assertEquals(ReviewIntent.Origin.WORKBENCH, resolved.origin());
        assertEquals(REPO, resolved.repository());
    }

    /** A PR recorded for another checkout is not this checkout's context: conflicting PR/local text stays local. */
    @Test
    void aPullRequestRecordedForAnotherCheckoutDoesNotLeak() {
        ReviewIntent resolved = resolve(Optional.of(prIntent(Path.of("/wt/pr-7"))), Path.of("/repo"),
                ReviewTabOpener.ReviewStart.TOUR);

        assertEquals(ReviewIntent.LocalChanges.INSTANCE, resolved.target());
        assertEquals(new ReviewIntent.Local(Path.of("/repo")), resolved.checkout());
    }

    @Test
    void anUnregisteredRepositoryWithNoContextIsAnErrorNotAGuess() {
        assertThrows(IllegalStateException.class, () -> ReviewTabOpener.resolveIntent(Optional.empty(),
                Path.of("/repo"), ReviewTabOpener.ReviewStart.TOUR, ReviewIntent.Origin.WORKBENCH,
                Optional::empty));
    }

    /** The intent is recorded on the project and read back, replaced by a later record. */
    @Test
    void theIntentIsRecordedOnTheProjectAndReplaced() {
        Project project = project("/wt/pr-7");
        assertTrue(ReviewTabOpener.recordedIntent(project).isEmpty());

        ReviewTabOpener.recordIntent(project, prIntent(Path.of("/wt/pr-7")));
        assertEquals(Optional.of(PR), ReviewTabOpener.recordedIntent(project).flatMap(ReviewIntent::pullRequestTarget));

        ReviewIntent local = ReviewIntent.local(REPO, new ReviewIntent.Local(Path.of("/wt/pr-7")), Optional.empty(),
                ReviewIntent.Origin.LOCAL_TREE, ReviewTour.Kind.TOUR);
        ReviewTabOpener.recordIntent(project, local);
        assertEquals(Optional.of(local), ReviewTabOpener.recordedIntent(project));
    }

    /** The PR row's identity is the row's URL; a row without one, or whose URL names another PR, is no identity. */
    @Test
    void thePullRequestRowIdentityComesOnlyFromItsUrl() {
        assertEquals(PR, PullRequestReview.pullRequestTarget(row(7, Optional.of("https://github.com/acme/app/pull/7"))));
        assertThrows(IllegalArgumentException.class,
                () -> PullRequestReview.pullRequestTarget(row(7, Optional.empty())));
        assertThrows(IllegalArgumentException.class,
                () -> PullRequestReview.pullRequestTarget(row(7, Optional.of("https://github.com/acme/app/pull/8"))));
        assertThrows(IllegalArgumentException.class,
                () -> PullRequestReview.pullRequestTarget(row(7, Optional.of("not a url"))));
    }

    private static OpenPullRequest row(int number, Optional<String> url) {
        return new OpenPullRequest(number, "title", "pr-" + number, "main", false, Optional.empty(), url, false,
                Set.of());
    }

    // ---- the empty-review offer -------------------------------------------

    /**
     * A checkout no review was ever prepared for (no findings, no tour):
     * the open still creates the content and reloads it — the click is not
     * lost — and ends in the offer. Declining stops there.
     */
    @Test
    void anEmptyReviewOffersThePreparationAndDecliningStopsThere() {
        ReviewTabOpener opener = opener(scopeSource(), new RecordingPreparation(false, false));

        opener.openIn(project("/repo"), Optional.of(link));

        assertTrue(calls.contains("offer: " + dir("/repo") + " scope-1"), calls::toString);
        assertTrue(calls.indexOf("startLiveReview") < calls.indexOf("offer: " + dir("/repo") + " scope-1"),
                "the window opens before the offer: " + calls);
        assertTrue(calls.stream().noneMatch(call -> call.startsWith("launch")), calls::toString);
    }

    /** Accepting the offer launches the preparation against the same checkout. */
    @Test
    void acceptingTheOfferLaunchesThePreparation() {
        ReviewTabOpener opener = opener(scopeSource(), new RecordingPreparation(false, true));

        opener.openIn(project("/repo"), Optional.of(link));

        assertEquals(List.of(
                "saveDocuments",
                "placeholder: Loading review…",
                "resolve: " + dir("/repo") + " link=" + link.id(),
                "hasData: scope-1",
                "startLiveReview",
                "openWorkbench",
                "reloadTab",
                "offer: " + dir("/repo") + " scope-1",
                "launch: " + dir("/repo") + " scope-1"), calls);
    }

    /** An open without the offer (a PR opened in the workbench) opens the window and asks nothing. */
    @Test
    void anOpenWithoutTheOfferNeverOffersAnEmptyReview() {
        ReviewTabOpener opener = opener(scopeSource(), new RecordingPreparation(false, true));

        opener.openIn(project("/repo"), Optional.empty(), false);

        assertTrue(calls.contains("openWorkbench"), calls::toString);
        assertTrue(calls.contains("reloadTab"), calls::toString);
        assertTrue(calls.stream().noneMatch(call -> call.startsWith("offer") || call.startsWith("launch")),
                calls::toString);
    }

    /**
     * A review session's own open (its review is being prepared) keeps the
     * session link for the mint and never offers a second preparation.
     */
    @Test
    void aStartedReviewsOpenBindsItsSessionAndOffersNothing() {
        ReviewTabOpener opener = opener(scopeSource(), new RecordingPreparation(false, true));

        opener.openIn(project("/repo"), Optional.of(link), false);

        assertTrue(calls.contains("resolve: " + dir("/repo") + " link=" + link.id()), calls::toString);
        assertTrue(calls.contains("reloadTab"), calls::toString);
        assertTrue(calls.stream().noneMatch(call -> call.startsWith("offer") || call.startsWith("launch")),
                calls::toString);
    }

    /** A checkout with review data (findings or a tour) opens exactly as before — no offer, no nag. */
    @Test
    void aReviewWithFindingsOffersNothing() {
        ReviewTabOpener opener = opener(scopeSource(), preparations(true));

        opener.openIn(project("/repo"), Optional.of(link));

        assertTrue(calls.stream().noneMatch(call -> call.startsWith("offer")), calls::toString);
        assertTrue(calls.stream().noneMatch(call -> call.startsWith("launch")), calls::toString);
    }

    /** A failed mint records no outcome, so no offer follows the (still successful) open. */
    @Test
    void aFailedMintOffersNothing() {
        ReviewTabOpener opener = new ReviewTabOpener(
                host(),
                (checkout, linkSession) -> CompletableFuture
                        .failedFuture(new IllegalStateException("not a git checkout")),
                recordingLoading(), new RecordingPreparation(false, true));

        opener.openIn(project("/nowhere"), Optional.of(link));

        assertTrue(calls.contains("startLiveReview"), calls::toString);
        assertTrue(calls.stream().noneMatch(call -> call.startsWith("offer")), calls::toString);
    }

    /** The probe runs in the background half, before the EDT half finishes the open. */
    @Test
    void theDataProbeRunsBeforeTheWindowOpens() {
        ReviewTabOpener opener = opener(scopeSource(), preparations(false));

        opener.openIn(project("/repo"), Optional.of(link));

        assertTrue(calls.indexOf("hasData: scope-1") >= 0, calls::toString);
        assertTrue(calls.indexOf("hasData: scope-1") < calls.indexOf("startLiveReview"),
                calls::toString);
    }

    /** A preparation seam recording its calls; the probe answers {@code withData}, the offer returns {@code accepted}. */
    private final class RecordingPreparation implements ReviewTabOpener.Preparation {

        private final boolean withData;
        private final boolean accepted;

        RecordingPreparation(boolean withData, boolean accepted) {
            this.withData = withData;
            this.accepted = accepted;
        }

        @Override
        public boolean hasData(ReviewScope scope) {
            calls.add("hasData: " + scope.id());
            return withData;
        }

        @Override
        public boolean offer(Project project, Path checkout, ReviewScope scope) {
            calls.add("offer: " + checkout + " " + scope.id());
            return accepted;
        }

        @Override
        public void launch(Project project, Path checkout, ReviewScope scope) {
            calls.add("launch: " + checkout + " " + scope.id());
        }
    }

    /** A preparation seam recording its calls; {@code withData} answers the probe, {@code accepted} the offer. */
    private RecordingPreparation preparations(boolean withData) {
        return new RecordingPreparation(withData, false);
    }

    /** A scope source that records the mint and always succeeds. */
    private ReviewTabOpener.ScopeSource scopeSource() {
        return (checkout, linkSession) -> {
            calls.add("resolve: " + checkout + " link=" + linkSession.map(s -> s.id().toString())
                    .orElse("<unbound>"));
            return CompletableFuture.completedFuture(scope());
        };
    }

    /** The host seam recording its calls. */
    private ReviewTabOpener.Host host() {
        return new ReviewTabOpener.Host() {
            @Override
            public void startLiveReview(Project project) {
                calls.add("startLiveReview");
            }

            @Override
            public void saveDocuments(Project project) {
                calls.add("saveDocuments");
            }

            @Override
            public void reloadTab(Project project) {
                calls.add("reloadTab");
            }

            @Override
            public void showScope(Project project, ReviewScope scope) {
                calls.add("showScope: " + scope.id());
            }

            @Override
            public void openWorkbench(Project project) {
                calls.add("openWorkbench");
            }
        };
    }

    /**
     * The loading seam recording the placeholder — the hook the open path
     * runs before any platform call — then driving the background half and
     * the EDT half, as the production progress task does.
     */
    private ReviewTabOpener.Loading recordingLoading() {
        return (project, text, background, done) -> {
            calls.add("placeholder: " + text);
            background.run();
            done.run();
        };
    }

    private ReviewTabOpener opener(ReviewTabOpener.ScopeSource scopes) {
        // Data present by default: the plain open paths must keep their
        // exact recorded shape; the offer's own tests pass their seam.
        return opener(scopes, preparations(true));
    }

    private ReviewTabOpener opener(ReviewTabOpener.ScopeSource scopes, ReviewTabOpener.Preparation preparations) {
        return new ReviewTabOpener(host(), scopes, recordingLoading(), preparations);
    }

    private static ReviewScope scope() {
        return new ReviewScope("scope-1", ReviewScope.Kind.WORKING_TREE, Path.of("/repo"),
                Optional.empty(), "main", "head", Optional.empty(), Optional.empty(), Optional.empty());
    }

    private static ManagedAgentSession session() {
        return new ManagedAgentSession.Builder(ManagedSessionId.newId(), RepositoryId.newId(),
                "Task", AgentBinding.unlaunched(AgentKind.PI, SessionMode.WRITES),
                SessionWorkspace.inRepository(Path.of("/repo").toAbsolutePath()), Instant.EPOCH).build();
    }

    /**
     * The absolute form of a POSIX-style fixture path on this host, so the
     * opener's checkout comparisons and printed paths agree on every OS.
     */
    private static String dir(String path) {
        return Path.of(path).toAbsolutePath().toString();
    }

    /**
     * A live {@link Project} stand-in: it answers {@code getBasePath()} and
     * {@code isDisposed()} — the two project APIs the open paths read — and
     * carries the project user data the pending-target seam lives on,
     * recording every non-null put so the tests can see recording order.
     */
    private Project project(String path) {
        String basePath = dir(path);
        Map<Key<?>, Object> userData = new HashMap<>();
        return (Project) Proxy.newProxyInstance(
                ReviewTabOpenerTest.class.getClassLoader(),
                new Class<?>[] {Project.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBasePath" -> basePath;
                    case "isDisposed" -> false;
                    case "putUserData" -> {
                        userData.put((Key<?>) args[0], args[1]);
                        if (args[1] != null) {
                            calls.add("record: " + args[1]);
                        }
                        yield null;
                    }
                    case "getUserData" -> userData.get(args[0]);
                    case "toString" -> "project@" + basePath;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args[0] == proxy;
                    default -> defaultValue(method.getReturnType());
                });
    }

    /**
     * A {@code Project} stand-in for the concurrency test: the same
     * surface as {@link #project(String)} except its user data is a
     * synchronized map (it must take the take path's null clears, which
     * a {@code ConcurrentHashMap} refuses) and it records nothing — the
     * pool threads touch the user data directly, so the recording list
     * must stay single-threaded.
     */
    private static Project concurrentProject(String path) {
        String basePath = dir(path);
        Map<Key<?>, Object> userData = Collections.synchronizedMap(new HashMap<>());
        return (Project) Proxy.newProxyInstance(
                ReviewTabOpenerTest.class.getClassLoader(),
                new Class<?>[] {Project.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBasePath" -> basePath;
                    case "isDisposed" -> false;
                    case "putUserData" -> {
                        userData.put((Key<?>) args[0], args[1]);
                        yield null;
                    }
                    case "getUserData" -> userData.get(args[0]);
                    case "toString" -> "project@" + basePath;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args[0] == proxy;
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Project disposedProject(String path) {
        String basePath = dir(path);
        return (Project) Proxy.newProxyInstance(
                ReviewTabOpenerTest.class.getClassLoader(),
                new Class<?>[] {Project.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBasePath" -> basePath;
                    case "isDisposed" -> true;
                    case "toString" -> "project@" + basePath;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args[0] == proxy;
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == float.class) {
            return 0f;
        }
        return 0d;
    }
}
