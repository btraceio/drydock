package app.drydock.git;

import app.drydock.domain.PullRequestTarget;
import app.drydock.git.GhCliService.PrInfo.PrLifecycle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

@EnabledOnOs({OS.MAC, OS.LINUX})
class GhCliPullRequestTargetTest {
    private static Path gh(Path dir, String output, int exit) throws Exception {
        Path script = dir.resolve("scripted-gh");
        Files.writeString(script, "#!/bin/sh\nprintf '%s\\n' \"$@\" > '" + dir.resolve("args") + "'\n"
                + "printf '%s' '" + output + "'\nexit " + exit + "\n");
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    @Test
    void queriesExactRepositoryAndNumberNotAHeadBranch(@TempDir Path dir) throws Exception {
        Path script = gh(dir, """
                {"number":898,"state":"CLOSED","isDraft":false,"headRefName":"main",
                 "title":"A fork PR","url":"https://github.com/DataDog/java-profiler/pull/898"}
                """, 0);
        var result = GhCliService.pullRequestWith(script, dir,
                Optional.of("github.com/DataDog/java-profiler"), 898).orElseThrow();
        assertEquals(898, result.number());
        assertEquals(PrLifecycle.CLOSED, result.state());
        assertEquals(List.of("pr", "view", "898", "--json", "number,state,isDraft,headRefName,title,url",
                "--repo", "github.com/DataDog/java-profiler"), Files.readAllLines(dir.resolve("args")));
    }

    @Test
    void urlReviewRequiresAnOpenExactMatchAndBothCommitIds(@TempDir Path dir) throws Exception {
        var target = PullRequestTarget.fromReviewUrl("https://github.com/Owner/Repo/pull/81/files#diff-a");
        String base = "a".repeat(40);
        String head = "b".repeat(40);
        String json = """
                {"title":"From fork","state":"OPEN","isDraft":true,"url":"https://github.com/owner/repo/pull/81",
                 "baseRefOid":"%s","headRefOid":"%s"}
                """.formatted(base, head);
        var pr = GhCliService.reviewPullRequestWith(gh(dir, json, 0), dir, target);
        assertEquals(new GhCliService.ReviewPullRequest(target, "From fork", base, head), pr);
        assertEquals(List.of("pr", "view", "81", "--repo", "github.com/Owner/Repo", "--json",
                "url,title,state,baseRefOid,headRefOid"), Files.readAllLines(dir.resolve("args")));
        for (String invalid : List.of(json.replace("owner/repo", "other/repo"), json.replace("/81", "/18"),
                json.replace("OPEN", "MERGED"), json.replace("OPEN", "CLOSED"), json.replace(base, "origin/main"))) {
            assertThrows(IllegalStateException.class, () -> GhCliService.parseReviewPullRequest(target, invalid));
        }
    }

    @Test
    void failedAndMalformedLookupsDoNotReturnAnotherPr(@TempDir Path dir) throws Exception {
        assertTrue(GhCliService.pullRequestWith(gh(dir, "offline", 1), dir, Optional.of("o/r"), 898).isEmpty());
        assertTrue(GhCliService.pullRequestWith(gh(dir, "not json", 0), dir, Optional.of("o/r"), 898).isEmpty());
        assertTrue(GhCliService.pullRequestWith(gh(dir,
                "{\"number\":943,\"headRefName\":\"branch\"}", 0), dir, Optional.of("o/r"), 898).isEmpty());
        Files.delete(dir.resolve("args"));
        assertThrows(IllegalArgumentException.class,
                () -> GhCliService.pullRequestWith(dir.resolve("scripted-gh"), dir, Optional.of("--bad"), 898));
        assertFalse(Files.exists(dir.resolve("args")));
    }

    @Test
    void theSameRepositoryReadKeepsASameRepositoryPrAndNamesTheCrossRepositoryField(@TempDir Path dir) throws Exception {
        Path script = gh(dir, """
                {"number":898,"state":"OPEN","isDraft":false,"headRefName":"feature/x",
                 "title":"Same repository","url":"https://github.com/o/r/pull/898","isCrossRepository":false}
                """, 0);
        var result = GhCliService.sameRepositoryPullRequestWith(script, dir, Optional.of("o/r"), 898).orElseThrow();
        assertEquals(898, result.number());
        assertEquals(List.of("pr", "view", "898", "--json",
                "number,state,isDraft,headRefName,title,url,isCrossRepository", "--repo", "o/r"),
                Files.readAllLines(dir.resolve("args")));
    }

    @Test
    void theSameRepositoryReadDropsAForkHeadLikeAMissingRead(@TempDir Path dir) throws Exception {
        Path fork = gh(dir, """
                {"number":899,"state":"OPEN","isDraft":false,"headRefName":"patch-1",
                 "title":"From a fork","url":"https://github.com/o/r/pull/899","isCrossRepository":true}
                """, 0);
        assertTrue(GhCliService.sameRepositoryPullRequestWith(fork, dir, Optional.of("o/r"), 899).isEmpty(),
                "a fork's head branch may name a branch the base remote does not carry");
        assertTrue(GhCliService.sameRepositoryPullRequestWith(gh(dir, "offline", 1), dir, Optional.of("o/r"), 899)
                .isEmpty());
    }
}
