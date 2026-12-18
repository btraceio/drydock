package app.drydock.git;

import app.drydock.git.GhMergeService.Merged;
import app.drydock.git.GhMergeService.Refused;
import app.drydock.git.GhMergeService.Unavailable;
import app.drydock.git.GhMergeService.Unknown;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static app.drydock.git.GhCliPullRequestListingTest.scriptedGh;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The merge write's argv and outcomes, driven by a scripted gh: exit 0 is
 * a merge, a post-merge branch-cleanup failure is also a merge, and every
 * other failure says what it refused or that it does not know.
 */
class GhMergeServiceTest {

    @Test
    void theCommandIsSquashWithBranchDeletionAndAnExplicitRepositorySelector() {
        assertEquals(List.of("gh", "pr", "merge", "12", "--squash", "--delete-branch", "--repo", "o/r"),
                GhMergeService.command(Path.of("gh"), Optional.of("o/r"), 12));
        assertEquals(List.of("gh", "pr", "merge", "12", "--squash", "--delete-branch"),
                GhMergeService.command(Path.of("gh"), Optional.empty(), 12),
                "no repository setting: gh resolves the repository from its cwd");
    }

    @Test
    void aNonPositiveNumberIsRefusedBeforeAnyProcess() {
        assertThrows(IllegalArgumentException.class, () -> GhMergeService.mergeWith(
                Optional.of(Path.of("gh")), Path.of("."), Optional.empty(), 0, Duration.ofSeconds(1)));
    }

    @Test
    void missingGhIsUnavailable() {
        GhMergeService.Outcome outcome = GhMergeService.mergeWith(Optional.empty(), Path.of("."),
                Optional.empty(), 12, Duration.ofSeconds(1));

        assertInstanceOf(Unavailable.class, outcome);
    }

    @Test
    void anInvalidRepositoryNeverReachesGh(@TempDir Path dir) throws Exception {
        Path receipt = dir.resolve("receipt.txt");
        Path gh = scriptedGh(dir, "printf 'args=%s\\n' \"$*\" >> " + receipt + "\n");

        GhMergeService.Outcome outcome = GhMergeService.mergeWith(Optional.of(gh), dir,
                Optional.of("--repo=evil"), 12, Duration.ofSeconds(1));

        assertInstanceOf(Refused.class, outcome);
        assertTrue(!Files.exists(receipt));
    }

    @EnabledOnOs({OS.MAC, OS.LINUX})
    @Test
    void exitZeroIsAMergeAndCarriesNoNote(@TempDir Path dir) throws Exception {
        Path receipt = dir.resolve("receipt.txt");
        Path gh = scriptedGh(dir, "printf 'args=%s\\n' \"$*\" >> " + receipt + "\n"
                + "printf '✓ Squashed and merged pull request #12'\\n");

        GhMergeService.Outcome outcome = GhMergeService.mergeWith(Optional.of(gh), dir,
                Optional.of("o/r"), 12, Duration.ofSeconds(15));

        assertEquals(List.of("args=pr merge 12 --squash --delete-branch --repo o/r"), Files.readAllLines(receipt));
        assertEquals(new Merged(""), assertInstanceOf(Merged.class, outcome));
    }

    @EnabledOnOs({OS.MAC, OS.LINUX})
    @Test
    void aFailedBranchDeletionAfterTheMergeIsStillAMerge(@TempDir Path dir) throws Exception {
        // gh deletes the branches only after the merge succeeded, so its
        // "failed to delete" errors name a cleanup failure, not a refused
        // merge. A head branch checked out in another worktree -- what
        // Drydock's session worktrees routinely are -- lands here.
        Path gh = scriptedGh(dir, "echo 'failed to delete local branch: feature/x' >&2\nexit 1\n");

        GhMergeService.Outcome outcome = GhMergeService.mergeWith(Optional.of(gh), dir,
                Optional.empty(), 12, Duration.ofSeconds(15));

        Merged merged = assertInstanceOf(Merged.class, outcome);
        assertTrue(merged.note().contains("feature/x"), merged::toString);
    }

    @EnabledOnOs({OS.MAC, OS.LINUX})
    @Test
    void anyOtherNonZeroExitRefusedTheMerge(@TempDir Path dir) throws Exception {
        Path gh = scriptedGh(dir, "echo 'Pull request #12 is not mergeable: the base branch is protected' >&2\n"
                + "exit 1\n");

        GhMergeService.Outcome outcome = GhMergeService.mergeWith(Optional.of(gh), dir,
                Optional.empty(), 12, Duration.ofSeconds(15));

        Refused refused = assertInstanceOf(Refused.class, outcome);
        assertTrue(refused.message().contains("not mergeable"), refused::toString);
    }

    @EnabledOnOs({OS.MAC, OS.LINUX})
    @Test
    void aTimeoutIsUnknownNotRefused(@TempDir Path dir) throws Exception {
        Path gh = scriptedGh(dir, "exec sleep 30\n");

        GhMergeService.Outcome outcome = GhMergeService.mergeWith(Optional.of(gh), dir,
                Optional.empty(), 12, Duration.ofMillis(300));

        Unknown unknown = assertInstanceOf(Unknown.class, outcome);
        assertTrue(unknown.message().contains("unknown"), unknown::toString);
    }
}
