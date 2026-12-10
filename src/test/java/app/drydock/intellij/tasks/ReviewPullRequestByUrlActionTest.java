package app.drydock.intellij.tasks;

import app.drydock.domain.PullRequestTarget;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SshRemote;
import app.drydock.projects.SharedProject;
import app.drydock.review.tour.ReviewTour;
import com.intellij.openapi.progress.ProcessCanceledException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReviewPullRequestByUrlActionTest {
    private static final Runnable NOT_CANCELED = () -> { };

    @Test
    void acceptsBrowserPrLinksAndDiscardsViewAndCommentContext() {
        PullRequestTarget expected = new PullRequestTarget("github.com/Owner/example", 7);
        for (String suffix : List.of("", "/", "/files?diff=split#diff-a", "/commits/deadbeef", "#issuecomment-25")) {
            assertEquals(expected, PullRequestTarget.fromReviewUrl(" https://GitHub.com/Owner/example/pull/7" + suffix + "\n"));
        }
        for (String url : List.of("owner/example#7", "http://github.com/Owner/example/pull/7",
                "https://github.example/Owner/example/pull/7", "https://github.com.bad/Owner/example/pull/7",
                "https://github.com@evil.example/Owner/example/pull/7", "https://github.com/Owner/example/issues/7",
                "https://github.com/Owner/example/pull/0", "https://github.com/Owner/example/pull/2147483648",
                "https://github.com/Owner%2Fexample/pull/7", "https://github.com/Owner/../pull/7",
                "https://github.com:443/Owner/example/pull/7", "https://github.com:8443/Owner/example/pull/7",
                "https://github.com/-owner/example/pull/7", "https://github.com/Owner/-example/pull/7")) {
            assertThrows(IllegalArgumentException.class, () -> PullRequestTarget.fromReviewUrl(url), url);
        }
    }

    @Test
    void matchingUsesExactBaseRepositoryAndExplicitSettingsTakePrecedence() {
        SharedProject byOrigin = local("base-clone");
        SharedProject byOverride = local("fork-clone");
        SharedProject overrideDoesNotMatch = local("different-mapping");
        SharedProject differentHost = local("enterprise");
        SharedProject nameOnly = local("repo");
        SharedProject sshOnly = SharedProject.remote(RepositoryId.newId(), new SshRemote("box", "/src/repo"),
                "SSH only", Instant.EPOCH);
        Map<SharedProject, String> overrides = Map.of(byOverride, "OWNER/Repo", sshOnly, "owner/repo",
                overrideDoesNotMatch, "other/repo", differentHost, "enterprise.example/owner/repo");
        Map<SharedProject, String> origins = Map.of(byOrigin, "github.com/owner/repo",
                byOverride, "github.com/fork/repo", overrideDoesNotMatch, "github.com/owner/repo");
        PullRequestTarget target = PullRequestTarget.fromReviewUrl("https://github.com/Owner/Repo/pull/7");
        assertEquals(List.of(byOrigin, byOverride), UrlReviewPreparation.discover(
                List.of(byOrigin, byOverride, overrideDoesNotMatch, differentHost, nameOnly, sshOnly), target,
                project -> Optional.ofNullable(overrides.get(project)), project -> Optional.ofNullable(origins.get(project)),
                NOT_CANCELED).matches());
        assertEquals(List.of(), UrlReviewPreparation.discover(List.of(nameOnly), target,
                project -> Optional.empty(), project -> Optional.empty(), NOT_CANCELED).matches());
    }

    @Test
    void oneUnreadableCheckoutDoesNotHideTheOtherRegistrations() {
        SharedProject missing = local("moved-away");
        SharedProject matching = local("base-clone");
        SharedProject other = local("other");
        PullRequestTarget target = PullRequestTarget.fromReviewUrl("https://github.com/owner/repo/pull/7");
        Map<SharedProject, String> origins = Map.of(matching, "github.com/owner/repo", other, "github.com/x/y");
        UrlReviewPreparation.Discovery found = UrlReviewPreparation.discover(List.of(missing, matching, other), target,
                project -> Optional.empty(), project -> {
                    if (project == missing) {
                        throw new IllegalStateException("Could not run Git in /moved-away");
                    }
                    return Optional.ofNullable(origins.get(project));
                }, NOT_CANCELED);

        assertEquals(List.of(matching), found.matches());
        assertEquals(List.of(new UrlReviewPreparation.Uninspectable(missing, "Could not run Git in /moved-away")),
                found.uninspectable());

        UrlReviewPreparation.Discovery none = UrlReviewPreparation.discover(List.of(missing, other), target,
                project -> Optional.empty(), project -> {
                    if (project == missing) {
                        throw new IllegalStateException("Could not run Git in /moved-away");
                    }
                    return Optional.ofNullable(origins.get(project));
                }, NOT_CANCELED);
        String message = ReviewPullRequestByUrlAction.noMatchMessage(target, none);
        assertTrue(message.startsWith("No locally registered Drydock project matches github.com/owner/repo."), message);
        assertTrue(message.contains("could not be inspected") && message.contains("moved-away")
                && message.contains("Could not run Git in /moved-away"), message);
        assertFalse(message.contains(other.root().toString()), "a confirmed nonmatch is not listed as uninspectable");
        assertFalse(ReviewPullRequestByUrlAction.noMatchMessage(target,
                new UrlReviewPreparation.Discovery(List.of(), List.of())).contains("could not be inspected"));
    }

    @Test
    void cancellationStillEndsDiscovery() {
        PullRequestTarget target = PullRequestTarget.fromReviewUrl("https://github.com/owner/repo/pull/7");
        List<SharedProject> projects = List.of(local("a"), local("b"));
        assertThrows(ProcessCanceledException.class, () -> UrlReviewPreparation.discover(projects, target,
                project -> Optional.empty(), project -> Optional.empty(), () -> {
                    throw new ProcessCanceledException();
                }));
        assertThrows(ProcessCanceledException.class, () -> UrlReviewPreparation.discover(projects, target,
                project -> Optional.empty(), project -> {
                    throw new ProcessCanceledException();
                }, NOT_CANCELED));
    }

    @Test
    void twoRegisteredClonesOfOneRepositoryGetDifferentNewReviewDirectories() {
        SharedProject first = local("repo");
        SharedProject second = local("repo");
        Path home = Path.of("/home/me").toAbsolutePath();
        Path worktrees = Path.of("/wt").toAbsolutePath();
        Path a = UrlReviewPreparation.newWorktreeDirectory(home, Optional.empty(), first, "pr-7");
        Path b = UrlReviewPreparation.newWorktreeDirectory(home, Optional.empty(), second, "pr-7");

        assertNotEquals(a, b);
        assertEquals(a, UrlReviewPreparation.newWorktreeDirectory(home, Optional.empty(), first, "pr-7"), "stable");
        assertTrue(a.getFileName().toString().startsWith("repo-") && a.getFileName().toString().endsWith("-pr-7"),
                a::toString);
        assertEquals(worktrees, UrlReviewPreparation.newWorktreeDirectory(home, Optional.of(worktrees),
                first, "pr-7").getParent());
    }

    @Test
    void cancelAndAClosedDialogStartNothing() {
        for (boolean sphinx : new boolean[] {false, true}) {
            String[] choices = ReviewPullRequestByUrlAction.methodChoices(sphinx);
            assertEquals("Cancel", choices[choices.length - 1]);
            assertEquals(Optional.empty(), ReviewPullRequestByUrlAction.methodFor(choices.length - 1, sphinx));
            assertEquals(Optional.empty(), ReviewPullRequestByUrlAction.methodFor(-1, sphinx));
            assertEquals(Optional.empty(), ReviewPullRequestByUrlAction.methodFor(choices.length, sphinx));
            assertEquals(Optional.of(new ReviewPullRequestByUrlAction.Method(ReviewTour.Kind.SECTIONS, false)),
                    ReviewPullRequestByUrlAction.methodFor(0, sphinx));
            assertEquals(Optional.of(new ReviewPullRequestByUrlAction.Method(ReviewTour.Kind.TOUR, false)),
                    ReviewPullRequestByUrlAction.methodFor(1, sphinx));
        }
        assertEquals(Optional.of(new ReviewPullRequestByUrlAction.Method(ReviewTour.Kind.TOUR, true)),
                ReviewPullRequestByUrlAction.methodFor(2, true));
    }

    @Test
    void aCancelAfterTheCheckoutWasCreatedSaysWhereItWasKept() {
        Path kept = Path.of("/wt/repo-pr-7").toAbsolutePath();
        String message = UrlReviewPreparation.keptAfterCancel(7, kept);
        assertTrue(message.contains("PR #7") && message.contains(kept.toString()) && message.contains("kept"), message);
    }

    private static SharedProject local(String name) {
        return SharedProject.local(RepositoryId.newId(), Path.of("/").toAbsolutePath().resolve(name), name, Instant.EPOCH);
    }
}
