package app.drydock.github;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The two answers the own-pull-request check compares: the PR's author and the gh user. */
class GitHubReviewServiceLoginTest {

    @Test
    void thePullRequestsAuthorIsReadFromGhPrView() {
        assertEquals(Optional.of("octocat"),
                GitHubReviewService.parseAuthorLogin("{\"author\":{\"id\":\"MDQ\",\"login\":\"octocat\"}}"));
        assertEquals(Optional.empty(), GitHubReviewService.parseAuthorLogin("{\"author\":{\"login\":\"\"}}"));
        assertEquals(Optional.empty(), GitHubReviewService.parseAuthorLogin("{\"author\":null}"));
        assertEquals(Optional.empty(), GitHubReviewService.parseAuthorLogin("not json"));
    }

    @Test
    void theViewerIsReadFromGhApiUser() {
        assertEquals(Optional.of("octocat"),
                GitHubReviewService.parseViewerLogin("{\"login\":\"octocat\",\"id\":1,\"type\":\"User\"}"));
        assertEquals(Optional.empty(), GitHubReviewService.parseViewerLogin("{\"message\":\"Bad credentials\"}"));
        assertEquals(Optional.empty(), GitHubReviewService.parseViewerLogin(""));
    }
}
