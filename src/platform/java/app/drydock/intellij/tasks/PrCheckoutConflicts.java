package app.drydock.intellij.tasks;

import app.drydock.git.GhCliService.ReviewPullRequest;
import app.drydock.git.PrReviewCheckout;
import app.drydock.git.PrReviewCheckout.ConflictException;
import app.drydock.git.PrReviewCheckout.Decision;
import app.drydock.git.PrReviewCheckout.Resolution;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * The reuse-or-delete resolution of a checkout that conflicts with the PR being reviewed. The
 * dialog is the only source of a {@link Resolution}: {@link PrReviewCheckout} never moves or
 * deletes a {@code pr-<n>} branch, resets a worktree, or discards local changes without one.
 */
final class PrCheckoutConflicts {
    private static final System.Logger LOG = System.getLogger(PrCheckoutConflicts.class.getName());
    private static final String TITLE = "Prepare PR Checkout";
    /** Bounds only the dialog OPENING; once it is open, the user's think time is unbounded. */
    private static final long OPEN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long POLL_MILLIS = 100;

    private PrCheckoutConflicts() { }

    /**
     * Prepares the checkout, putting every {@link ConflictException} to the user. The answer is
     * sealed to the conflict it was asked about: prepare applies a decision only to a conflict of
     * the kind it was given for, so a different conflict on the retry is asked about in its own
     * dialog instead of being silently settled by the earlier answer. The returned boolean is
     * {@link PrReviewCheckout#prepare}'s (whether this call created or recreated the worktree);
     * outer empty means the user cancelled a conflict dialog and no review starts. Blocking:
     * never on the EDT.
     */
    static Optional<Boolean> prepareResolvingConflicts(Project from, PrReviewCheckout git, Path mainRoot,
                                                       Path worktree, ReviewPullRequest pr,
                                                       ProgressIndicator indicator) {
        Optional<Decision> decision = Optional.empty();
        while (true) {
            try {
                return Optional.of(git.prepare(mainRoot, worktree, pr, indicator::checkCanceled, decision));
            } catch (ConflictException conflict) {
                // prepare only applies a decision to a conflict of the kind it was given for, with
                // the facts it was shown, so a throw here is a genuinely unanswered conflict — even
                // when an earlier answer is still pending for a different kind or moved facts.
                Optional<Resolution> answer = ask(from, conflict, indicator);
                if (answer.isEmpty()) {
                    return Optional.empty();
                }
                decision = Optional.of(new Decision(conflict.kind(), answer.get(),
                        conflict.dirty(), conflict.diverged()));
            }
        }
    }

    /** The dialog's buttons; the last one is always Cancel, and a closed dialog is Cancel too. */
    static String[] choices(ConflictException.Kind kind) {
        return kind == ConflictException.Kind.LEFTOVER_DIRECTORY
                ? new String[] { "Delete", "Cancel" }
                : new String[] { "Reuse", "Delete", "Cancel" };
    }

    /**
     * The button Enter activates. Reuse is the default while it loses nothing; once either option
     * discards local changes (a dirty worktree), Cancel takes the default so a reflexive Enter
     * can never destroy them.
     */
    static int defaultChoice(ConflictException conflict) {
        return conflict.dirty() ? choices(conflict.kind()).length - 1 : 0;
    }

    /** The resolution behind button {@code chosen} of {@link #choices}; Cancel, a closed dialog or no such button is none. */
    static Optional<Resolution> resolutionFor(int chosen, ConflictException.Kind kind) {
        if (kind == ConflictException.Kind.LEFTOVER_DIRECTORY) {
            return chosen == 0 ? Optional.of(Resolution.DELETE) : Optional.empty();
        }
        return switch (chosen) {
            case 0 -> Optional.of(Resolution.REUSE);
            case 1 -> Optional.of(Resolution.DELETE);
            default -> Optional.empty();
        };
    }

    /** What each option does to the conflicting thing, for the dialog and for tests. */
    static String message(ConflictException conflict) {
        return switch (conflict.kind()) {
            case STALE_BRANCH -> "The branch " + conflict.branch().orElseThrow() + " already exists and is not "
                    + "at the current PR head.\n"
                    + (conflict.diverged()
                            ? "It contains commits that are not part of the PR; moving it to the PR head keeps "
                                    + "them only in the branch's reflog, and deleting the branch drops its reflog "
                                    + "too, making them unreachable.\n"
                            : "It is an older state of this PR; moving it to the PR head loses nothing.\n")
                    + "\nReuse — move the branch to the PR head and check it out.\n"
                    + "Delete — delete the branch and create the checkout fresh.";
            case WORKTREE_BEHIND -> "The checkout " + conflict.worktree() + " is on "
                    + conflict.branch().orElseThrow() + " but not at the current PR head.\n"
                    + (conflict.diverged()
                            ? "The PR's history was rewritten since the checkout was made; Reuse keeps the "
                                    + "checkout's old state only in the branch's reflog.\n"
                            : "")
                    + (conflict.dirty()
                            ? "The checkout has local changes; either option discards them permanently, "
                                    + "including untracked files.\n"
                            : "")
                    + "\nReuse — move the checkout to the PR head.\n"
                    + "Delete — remove the checkout and its branch, then create it fresh.";
            case DIRTY -> "The checkout " + conflict.worktree() + " has local changes; tracked edits and "
                    + "untracked files are discarded permanently.\n"
                    + "\nReuse — reset the checkout to the PR head and keep it.\n"
                    + "Delete — remove the checkout and its branch, then create it fresh.";
            case LEFTOVER_DIRECTORY -> conflict.worktree() + " exists but is not a Git worktree of the project; "
                    + "it looks like what a removed checkout left behind.\n"
                    + "\nDelete — remove the directory permanently.";
        };
    }

    /**
     * Shows the conflict dialog on the EDT and waits for its answer; empty means Cancel (or the
     * dialog never opened, or the task was cancelled). Follows the review model dialog's pattern:
     * the background thread only ever waits on the answer.
     */
    private static Optional<Resolution> ask(Project from, ConflictException conflict, ProgressIndicator indicator) {
        CompletableFuture<Optional<Resolution>> answered = new CompletableFuture<>();
        AtomicBoolean claimed = new AtomicBoolean();
        ApplicationManager.getApplication().invokeLater(() -> {
            if (!claimed.compareAndSet(false, true)) {
                return; // the waiter gave up before the dialog could open
            }
            try {
                if (answered.isDone() || from.isDisposed()) {
                    return;
                }
                String[] choices = choices(conflict.kind());
                int chosen = Messages.showDialog(from, message(conflict), TITLE, choices,
                        defaultChoice(conflict), null);
                Optional<Resolution> answer = resolutionFor(chosen, conflict.kind());
                if (!answered.complete(answer) && answer.isPresent()) {
                    LOG.log(System.Logger.Level.WARNING,
                            "The checkout conflict dialog's answer arrived after the wait was abandoned");
                }
            } catch (RuntimeException e) {
                answered.completeExceptionally(e);
            } finally {
                answered.cancel(false); // no-op once settled; settles every other exit
            }
        }, ModalityState.nonModal());
        long openDeadline = System.nanoTime() + OPEN_TIMEOUT_NANOS;
        return awaitAnswer(answered, claimed, () -> indicator.isCanceled() || from.isDisposed(), openDeadline);
    }

    private static Optional<Resolution> awaitAnswer(CompletableFuture<Optional<Resolution>> answered,
                                                    AtomicBoolean claimed, BooleanSupplier abandoned,
                                                    long openDeadline) {
        while (true) {
            try {
                return answered.get(POLL_MILLIS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (abandoned.getAsBoolean()) {
                    return giveUp(answered, claimed);
                }
                if (System.nanoTime() - openDeadline >= 0 && claimed.compareAndSet(false, true)) {
                    answered.cancel(false);
                    LOG.log(System.Logger.Level.WARNING, "The checkout conflict dialog did not open in time");
                    return Optional.empty();
                }
            } catch (CancellationException e) {
                return Optional.empty();
            } catch (ExecutionException e) {
                LOG.log(System.Logger.Level.WARNING, "The checkout conflict dialog failed", e.getCause());
                return Optional.empty();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return giveUp(answered, claimed);
            }
        }
    }

    /** The waiter stops waiting: claims first, so a dialog that has not opened yet backs off. */
    private static Optional<Resolution> giveUp(CompletableFuture<Optional<Resolution>> answered,
                                               AtomicBoolean claimed) {
        claimed.set(true);
        answered.cancel(false);
        return Optional.empty();
    }
}
