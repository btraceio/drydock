package app.drydock.intellij.review;

import app.drydock.intellij.DrydockPluginService;
import app.drydock.intellij.DrydockSessionsListener;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.ProjectActivity;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import org.jetbrains.annotations.NotNull;

import java.awt.EventQueue;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;

/**
 * The project's live review: the one {@link ReviewTabProvider}, started the
 * first time the workbench or a review entry point asks for it and stopped
 * when the project closes. The review has no window of its own; the
 * workbench editor is where it is read.
 *
 * <p>A project a Drydock session covers (Q8, {@link ReviewTabVisibility})
 * starts its review when it opens ({@link Startup}), and a project that
 * becomes covered later starts it on the catalog change that covers it:
 * the source-editor finding marks and gutter jumps need the live review
 * before anyone opens the workbench.</p>
 */
@Service(Service.Level.PROJECT)
public final class ReviewService implements Disposable {

    private static final Logger LOG = System.getLogger(ReviewService.class.getName());

    private final Project project;
    /** Written on the EDT; null until the first start. Volatile: the coverage check reads it anywhere. */
    private volatile ReviewTabProvider provider;

    public ReviewService(Project project) {
        this.project = Objects.requireNonNull(project, "project");
    }

    /**
     * Starts {@code project}'s live review if it is not running yet (EDT):
     * its first load shows the loading status at once and runs off the EDT.
     */
    static void ensureStarted(Project project) {
        if (project.isDisposed()) {
            return;
        }
        project.getService(ReviewService.class).start();
    }

    /**
     * Starts the review once the project is covered: now, if it is, and on
     * every catalog change until then. The coverage check reads real paths,
     * so it runs on the plugin's executor; the start hops to the EDT.
     */
    private void startWhenCovered() {
        DrydockPluginService plugin = DrydockPluginService.getInstance();
        ApplicationManager.getApplication().getMessageBus().connect(this)
                .subscribe(DrydockSessionsListener.TOPIC, () -> checkCoverage(plugin));
        plugin.initialization().whenComplete((ignored, error) -> checkCoverage(plugin));
    }

    private void checkCoverage(DrydockPluginService plugin) {
        if (provider != null || project.isDisposed()) {
            return; // racy read: a late start is idempotent, a missed one waits for the next change
        }
        try {
            plugin.executor().execute(() -> {
                if (new ReviewTabVisibility(project).test(project)) {
                    ApplicationManager.getApplication().invokeLater(this::start, ModalityState.nonModal(),
                            unused -> project.isDisposed());
                }
            });
        } catch (RejectedExecutionException e) {
            LOG.log(Level.DEBUG, "The plugin is shutting down: the review is not started");
        }
    }

    private void start() {
        if (!EventQueue.isDispatchThread()) {
            throw new IllegalStateException("The live review starts on the EDT");
        }
        if (provider == null) {
            provider = new ReviewTabProvider(project);
        }
        provider.start();
    }

    @Override
    public void dispose() {
        ReviewTabProvider running = provider;
        provider = null;
        if (running != null) {
            running.dispose();
        }
    }

    /** Starts a covered project's review when the project opens. */
    public static final class Startup implements ProjectActivity {
        @Override
        public Object execute(@NotNull Project project, @NotNull Continuation<? super Unit> continuation) {
            if (ApplicationManager.getApplication().isUnitTestMode()) {
                return Unit.INSTANCE; // fixtures start the review they test themselves
            }
            project.getService(ReviewService.class).startWhenCovered();
            return Unit.INSTANCE;
        }
    }
}
