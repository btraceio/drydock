package app.drydock.intellij.tasks;

import app.drydock.config.UserConfig;
import app.drydock.domain.PullRequestTarget;
import app.drydock.git.GhCliService;
import app.drydock.git.GhCliService.ReviewPullRequest;
import app.drydock.git.PrReviewCheckout;
import app.drydock.intellij.DrydockPluginService;
import app.drydock.projects.SharedProject;
import app.drydock.review.ReviewIntent;
import app.drydock.review.tour.ReviewTour;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.ui.SimpleListCellRenderer;
import org.jetbrains.annotations.NotNull;

import javax.swing.JList;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Selection-independent entry point for the registered project's existing review launch. */
public final class ReviewPullRequestByUrlAction extends DumbAwareAction {
    private static final String TITLE = "Review PR by URL";
    private static final System.Logger LOG = System.getLogger(ReviewPullRequestByUrlAction.class.getName());
    private record CheckoutKey(Path root, int number) { }

    private static final Set<CheckoutKey> PREPARING = ConcurrentHashMap.newKeySet();

    public ReviewPullRequestByUrlAction() {
        super(TITLE + "…", "Review a GitHub pull request in a registered Drydock project", AllIcons.Actions.Diff);
    }

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.EDT;
    }

    @Override
    public void update(@NotNull AnActionEvent event) {
        Project project = event.getProject();
        event.getPresentation().setEnabledAndVisible(project != null && !project.isDisposed());
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent event) {
        Project from = event.getProject();
        if (from == null || from.isDisposed()) {
            return;
        }
        String input = Messages.showInputDialog(from, "Paste or type a GitHub pull request URL:", TITLE, null);
        if (input == null) {
            return;
        }
        PullRequestTarget target;
        try {
            target = PullRequestTarget.fromReviewUrl(input);
        } catch (IllegalArgumentException e) {
            Messages.showErrorDialog(from, "Use an HTTPS GitHub.com pull request link, such as "
                    + "https://github.com/owner/repository/pull/123.", TITLE);
            return;
        }
        review(from, target);
    }

    /**
     * Reviews {@code target} as a pasted URL would be, from the project match on: the session
     * menu's Review PR enters here with the PR its session already names. EDT.
     */
    static void review(Project from, PullRequestTarget target) {
        background(from, "Matching the PR to a Drydock project…", indicator -> {
            DrydockPluginService plugin = DrydockPluginService.getInstance();
            plugin.initialization().get(60, TimeUnit.SECONDS);
            if (plugin.sharedProjects().problem().isPresent()) {
                throw new IllegalStateException(plugin.sharedProjects().problem().get());
            }
            return new UrlReviewPreparation(plugin.sharedProjects(), new PrReviewCheckout())
                    .discover(target, indicator::checkCanceled);
        }, discovery -> chooseProject(from, target, discovery), () -> { }, () -> { });
    }

    private static void chooseProject(Project from, PullRequestTarget target, UrlReviewPreparation.Discovery discovery) {
        List<SharedProject> matches = discovery.matches();
        discovery.uninspectable().forEach(skipped -> LOG.log(System.Logger.Level.WARNING,
                "Could not inspect " + skipped.project().root() + " for " + target.repository() + ": " + skipped.reason()));
        if (matches.isEmpty()) {
            Messages.showErrorDialog(from, noMatchMessage(target, discovery), TITLE);
        } else if (matches.size() == 1) {
            loadReviewOptions(from, target, matches.getFirst());
        } else {
            JBPopupFactory.getInstance().createPopupChooserBuilder(matches)
                    .setTitle("Choose a Drydock Project for PR #" + target.number())
                    .setRenderer(new SimpleListCellRenderer<SharedProject>() {
                        @Override
                        public void customize(@NotNull JList<? extends SharedProject> list, SharedProject entry,
                                              int index, boolean selected, boolean hasFocus) {
                            setText(entry == null ? "" : entry.displayName() + " — " + entry.root());
                        }
                    })
                    .setItemChosenCallback(entry -> loadReviewOptions(from, target, entry))
                    .createPopup().showCenteredInCurrentWindow(from);
        }
    }

    /** No match: the checkouts that could not be read are named apart from the confirmed nonmatches. */
    static String noMatchMessage(PullRequestTarget target, UrlReviewPreparation.Discovery discovery) {
        StringBuilder message = new StringBuilder("No locally registered Drydock project matches ")
                .append(target.repository()).append(". Register its checkout in Drydock first.");
        if (!discovery.uninspectable().isEmpty()) {
            message.append("\n\nThese registered checkouts could not be inspected, so they may still match:");
            for (UrlReviewPreparation.Uninspectable skipped : discovery.uninspectable()) {
                message.append("\n").append(skipped.project().displayName()).append(" — ")
                        .append(skipped.project().root()).append(": ").append(skipped.reason());
            }
        }
        return message.toString();
    }

    private record Options(ReviewPullRequest pr, boolean sphinx, boolean sphinxAmbiguous) { }

    private static void loadReviewOptions(Project from, PullRequestTarget target, SharedProject project) {
        background(from, "Looking up PR #" + target.number() + "…", indicator -> {
            preparation().requireRegistered(project.id(), project.root(), project.displayName());
            try (GhCliService github = new GhCliService()) {
                ReviewPullRequest pr = github.reviewPullRequest(project.root(), target).get(20, TimeUnit.SECONDS);
                indicator.checkCanceled();
                boolean installed = WorktreeReview.sphinxAvailable(project.root());
                boolean ambiguous = installed && !new PrReviewCheckout().canUseSphinx(project.root(), target);
                return new Options(pr, installed && !ambiguous, ambiguous);
            }
        }, options -> chooseMethod(from, project, options), () -> { }, () -> { });
    }

    /** What a method choice starts: the review kind, and whether Sphinx runs it. */
    record Method(ReviewTour.Kind kind, boolean sphinx) { }

    /** The method dialog's buttons; the last one is always Cancel. */
    static String[] methodChoices(boolean sphinx) {
        return sphinx
                ? new String[] { "Section Review", "Educational Tour", "Sphinx Review", "Cancel" }
                : new String[] { "Section Review", "Educational Tour", "Cancel" };
    }

    /** The method behind button {@code chosen} of {@link #methodChoices}; Cancel, a closed dialog or no such button is none. */
    static Optional<Method> methodFor(int chosen, boolean sphinx) {
        return switch (chosen) {
            case 0 -> Optional.of(new Method(ReviewTour.Kind.SECTIONS, false));
            case 1 -> Optional.of(new Method(ReviewTour.Kind.TOUR, false));
            case 2 -> sphinx ? Optional.of(new Method(ReviewTour.Kind.TOUR, true)) : Optional.empty();
            default -> Optional.empty();
        };
    }

    private static void chooseMethod(Project from, SharedProject project, Options options) {
        ReviewPullRequest pr = options.pr();
        String message = "Project: " + project.displayName() + "\n" + project.root() + "\n\n"
                + pr.title() + "\n" + pr.target().url();
        if (options.sphinxAmbiguous()) {
            message += "\n\nSphinx is unavailable for this URL because it cannot select this repository unambiguously.";
        }
        int chosen = Messages.showDialog(from, message, TITLE, methodChoices(options.sphinx()), 0, null);
        methodFor(chosen, options.sphinx())
                .ifPresent(method -> prepare(from, project, pr, method.kind(), method.sphinx()));
    }

    private static void prepare(Project from, SharedProject project, ReviewPullRequest pr,
                                ReviewTour.Kind kind, boolean sphinx) {
        if (from.isDisposed()) {
            return;
        }
        WorktreeReview review = new WorktreeReview();
        Path mainRoot = project.root();
        CheckoutKey key = new CheckoutKey(mainRoot, pr.target().number());
        if (!PREPARING.add(key)) {
            Messages.showInfoMessage(from, "A checkout is already being prepared for this PR.", TITLE);
            return;
        }
        AtomicReference<Path> created = new AtomicReference<>();
        background(from, "Preparing the checkout for PR #" + pr.target().number() + "…", indicator -> {
            PrReviewCheckout git = new PrReviewCheckout();
            SharedProject registered = preparation(git).revalidate(project.id(), mainRoot, project.displayName(),
                    pr.target());
            Path worktree = preparation(git).worktreeFor(registered, pr.target(),
                    Path.of(System.getProperty("user.home")), UserConfig.load().worktreesDirectory());
            indicator.checkCanceled();
            if (review.focusOrRefuse(from, worktree, pr.target())) {
                return Optional.<Path>empty();
            }
            Optional<Boolean> prepared = PrCheckoutConflicts.prepareResolvingConflicts(from, git, mainRoot,
                    worktree, pr, indicator);
            if (prepared.isEmpty()) {
                return Optional.<Path>empty(); // the user cancelled the conflict dialog: no review
            }
            if (prepared.get()) {
                created.set(worktree);
            }
            return Optional.of(worktree);
        }, prepared -> prepared.ifPresent(worktree -> review.reviewPullRequest(from, mainRoot, worktree,
                ReviewIntent.pullRequest(project.id(), new ReviewIntent.Local(worktree), Optional.empty(),
                        pr.target(), ReviewIntent.Origin.PULL_REQUEST_URL, kind), pr, sphinx)),
                () -> Optional.ofNullable(created.get()).ifPresent(worktree -> Messages.showInfoMessage(from,
                        UrlReviewPreparation.keptAfterCancel(pr.target().number(), worktree), TITLE)),
                () -> PREPARING.remove(key));
    }

    private static UrlReviewPreparation preparation() {
        return preparation(new PrReviewCheckout());
    }

    private static UrlReviewPreparation preparation(PrReviewCheckout git) {
        return new UrlReviewPreparation(DrydockPluginService.getInstance().sharedProjects(), git);
    }

    @FunctionalInterface
    private interface BackgroundWork<T> {
        T run(ProgressIndicator indicator) throws Exception;
    }

    private static <T> void background(Project from, String status, BackgroundWork<T> work,
                                       Consumer<T> success, Runnable cancelled, Runnable finished) {
        ProgressManager.getInstance().run(new Task.Backgroundable(from, status, true) {
            private T result;

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    result = work.run(indicator);
                    indicator.checkCanceled();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    indicator.cancel();
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            }

            @Override
            public void onSuccess() {
                if (!from.isDisposed()) {
                    success.accept(result);
                }
            }

            @Override
            public void onThrowable(@NotNull Throwable error) {
                LOG.log(System.Logger.Level.WARNING, status, error);
                if (!from.isDisposed()) {
                    Throwable cause = error;
                    while (cause.getCause() != null && cause.getCause() != cause) {
                        cause = cause.getCause();
                    }
                    Messages.showErrorDialog(from, cause.getMessage() == null ? status + " failed." : cause.getMessage(), TITLE);
                }
            }

            @Override
            public void onCancel() {
                if (!from.isDisposed()) {
                    cancelled.run();
                }
            }

            @Override
            public void onFinished() {
                finished.run();
            }
        });
    }
}
