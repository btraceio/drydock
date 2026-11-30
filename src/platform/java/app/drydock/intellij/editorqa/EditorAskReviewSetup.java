package app.drydock.intellij.editorqa;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.intellij.openapi.editor.Document;

import app.drydock.editorqa.EditorAskDiffOrigin;
import app.drydock.editorqa.EditorAskHistoryStore;

/**
 * The blocking setup a restored review history needs, shared by the per-hunk
 * viewers of one review: a workbench opens one viewer per hunk, and each would
 * otherwise ask git about the same checkout, reread the same saved history and
 * hash the same side documents.
 *
 * <p>The checkout goes through {@link EditorAskCheckoutResolver#resolveReview},
 * exactly like a live review ask, and the saved records are loaded into the
 * model with it. One resolution is reused for {@link #REUSE_NANOS}, which spans
 * one attach cycle; after that the next viewer resolves (and reloads) again, so
 * a removed checkout or a moved main-checkout association is noticed. The
 * model, once seeded, stays current from the coordinator's events. Digests are
 * reused per document while its modification stamp is unchanged.</p>
 *
 * <p>Thread-safe; {@link #checkout} blocks, so never call it on the EDT.</p>
 */
final class EditorAskReviewSetup {
    private static final Logger LOG = System.getLogger(EditorAskReviewSetup.class.getName());

    /** How long one checkout resolution serves further hunk viewers. */
    static final long REUSE_NANOS = TimeUnit.SECONDS.toNanos(10);

    private record Key(Path checkout, String relativePath) { }

    private record Entry(long at, CompletableFuture<Optional<EditorAskCheckoutResolver.Resolution>> result) { }

    private record Digest(long stamp, String value) { }

    private final EditorAskCheckoutResolver resolver;
    private final EditorAskHistoryStore history;
    private final EditorAskUiModel model;
    private final LongSupplier clock;
    private final Map<Key, Entry> checkouts = new HashMap<>();   // guarded by this
    private final Map<Document, Digest> digests = new WeakHashMap<>(); // guarded by this

    EditorAskReviewSetup(EditorAskCheckoutResolver resolver, EditorAskHistoryStore history, EditorAskUiModel model) {
        this(resolver, history, model, System::nanoTime);
    }

    EditorAskReviewSetup(EditorAskCheckoutResolver resolver, EditorAskHistoryStore history, EditorAskUiModel model,
                         LongSupplier clock) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.history = Objects.requireNonNull(history, "history");
        this.model = Objects.requireNonNull(model, "model");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * The verified owner of a review checkout, its saved records seeded into
     * the model; empty when the checkout is refused. Blocking.
     */
    Optional<EditorAskCheckoutResolver.Resolution> checkout(Path checkout, String relativePath) {
        Key key = new Key(checkout, relativePath);
        long now = clock.getAsLong();
        var mine = new CompletableFuture<Optional<EditorAskCheckoutResolver.Resolution>>();
        CompletableFuture<Optional<EditorAskCheckoutResolver.Resolution>> shared = null;
        synchronized (this) {
            checkouts.values().removeIf(e -> now - e.at() >= REUSE_NANOS && e.result().isDone());
            Entry existing = checkouts.get(key);
            if (existing != null && now - existing.at() < REUSE_NANOS) {
                shared = existing.result();
            } else {
                checkouts.put(key, new Entry(now, mine));
            }
        }
        if (shared != null) {
            return shared.join();
        }
        try {
            Optional<EditorAskCheckoutResolver.Resolution> result = resolveAndLoad(checkout, relativePath);
            mine.complete(result);
            return result;
        } catch (RuntimeException | Error e) {
            synchronized (this) {
                Entry current = checkouts.get(key);
                if (current != null && current.result() == mine) {
                    checkouts.remove(key); // a failure is not remembered: the next viewer tries again
                }
            }
            mine.completeExceptionally(e);
            throw e;
        }
    }

    private Optional<EditorAskCheckoutResolver.Resolution> resolveAndLoad(Path checkout, String relativePath) {
        var outcome = resolver.resolveReview(checkout, relativePath);
        if (!(outcome instanceof EditorAskCheckoutResolver.Resolved resolved)) {
            // History is intact, but there is no checkout to place it in safely.
            LOG.log(Level.DEBUG, () -> "review history not restored: "
                    + ((EditorAskCheckoutResolver.Refused) outcome).reason());
            return Optional.empty();
        }
        String root = resolved.resolution().checkout().toString();
        model.load(root, history.records(root));
        return Optional.of(resolved.resolution());
    }

    /** The revision digest of {@code text}, the immutable content of {@code document} at {@code stamp}. */
    String digest(Document document, CharSequence text, long stamp) {
        synchronized (this) {
            Digest known = digests.get(document);
            if (known != null && known.stamp() == stamp) {
                return known.value();
            }
        }
        String value = EditorAskDiffOrigin.documentDigest(text);
        synchronized (this) {
            digests.put(document, new Digest(stamp, value));
        }
        return value;
    }
}
