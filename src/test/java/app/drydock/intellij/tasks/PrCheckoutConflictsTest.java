package app.drydock.intellij.tasks;

import app.drydock.git.PrReviewCheckout.ConflictException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The dialog mapping for a checkout that conflicts with the PR: buttons, answers, and what is said to be lost. */
class PrCheckoutConflictsTest {
    @TempDir Path temp;

    private ConflictException conflict(ConflictException.Kind kind, String branch, boolean diverged,
                                       boolean dirty) {
        return new ConflictException(kind, branch, temp.resolve("pr-17"), diverged, dirty, "unused");
    }

    @Test
    void everyKindButALeftoverOffersReuseDeleteAndCancel() {
        for (ConflictException.Kind kind : ConflictException.Kind.values()) {
            if (kind == ConflictException.Kind.LEFTOVER_DIRECTORY) {
                assertArrayEquals(new String[] { "Delete", "Cancel" }, PrCheckoutConflicts.choices(kind));
            } else {
                assertArrayEquals(new String[] { "Reuse", "Delete", "Cancel" }, PrCheckoutConflicts.choices(kind));
            }
        }
    }

    @Test
    void buttonIndicesMapToResolutionsAndEveryOtherAnswerCancels() {
        assertEquals(Optional.of(app.drydock.git.PrReviewCheckout.Resolution.REUSE),
                PrCheckoutConflicts.resolutionFor(0, ConflictException.Kind.STALE_BRANCH));
        assertEquals(Optional.of(app.drydock.git.PrReviewCheckout.Resolution.DELETE),
                PrCheckoutConflicts.resolutionFor(1, ConflictException.Kind.STALE_BRANCH));
        assertEquals(Optional.empty(), PrCheckoutConflicts.resolutionFor(2, ConflictException.Kind.STALE_BRANCH));
        assertEquals(Optional.empty(), PrCheckoutConflicts.resolutionFor(-1, ConflictException.Kind.DIRTY),
                "a closed dialog is Cancel");
        assertEquals(Optional.of(app.drydock.git.PrReviewCheckout.Resolution.DELETE),
                PrCheckoutConflicts.resolutionFor(0, ConflictException.Kind.LEFTOVER_DIRECTORY));
        assertEquals(Optional.empty(), PrCheckoutConflicts.resolutionFor(1, ConflictException.Kind.LEFTOVER_DIRECTORY));
    }

    @Test
    void aDivergedBranchIsToldItOnlySurvivesInTheReflogAndACleanOneThatNothingIsLost() {
        String diverged = PrCheckoutConflicts.message(conflict(ConflictException.Kind.STALE_BRANCH, "pr-17", true, false));
        assertTrue(diverged.contains("pr-17") && diverged.contains("reflog"), diverged);
        assertTrue(diverged.contains("unreachable"), "Delete drops the reflog too: " + diverged);
        String older = PrCheckoutConflicts.message(conflict(ConflictException.Kind.STALE_BRANCH, "pr-17", false, false));
        assertFalse(older.contains("reflog"), older);
        assertTrue(older.contains("loses nothing"), older);
    }

    @Test
    void enterDefaultsToReuseOnlyWhereItLosesNothingAndToCancelWhenDestructive() {
        assertEquals(0, PrCheckoutConflicts.defaultChoice(
                conflict(ConflictException.Kind.STALE_BRANCH, "pr-17", false, false)));
        assertEquals(2, PrCheckoutConflicts.defaultChoice(
                conflict(ConflictException.Kind.DIRTY, "pr-17", false, true)),
                "Enter must not activate reset --hard");
        assertEquals(2, PrCheckoutConflicts.defaultChoice(
                conflict(ConflictException.Kind.WORKTREE_BEHIND, "pr-17", false, true)));
    }

    @Test
    void dirtyConflictsSayTheChangesAreGoneForGoodIncludingUntrackedFiles() {
        String behind = PrCheckoutConflicts.message(conflict(ConflictException.Kind.WORKTREE_BEHIND, "pr-17", false, true));
        assertTrue(behind.contains("untracked files") && behind.contains("permanently"), behind);
        String dirty = PrCheckoutConflicts.message(conflict(ConflictException.Kind.DIRTY, "pr-17", false, true));
        assertTrue(dirty.contains("untracked files") && dirty.contains("permanently"), dirty);
    }

    @Test
    void aRewrittenPrHistoryIsNamedForAWorktreeBehindADivergedHead() {
        String rebased = PrCheckoutConflicts.message(conflict(ConflictException.Kind.WORKTREE_BEHIND, "pr-17", true, false));
        assertTrue(rebased.contains("rewritten") && rebased.contains("reflog"), rebased);
    }

    @Test
    void aLeftoverDirectoryIsOnlyOfferedForPermanentDeletion() {
        String leftover = PrCheckoutConflicts.message(conflict(ConflictException.Kind.LEFTOVER_DIRECTORY, null, false, false));
        assertTrue(leftover.contains("permanently") && !leftover.contains("Reuse"), leftover);
    }
}
