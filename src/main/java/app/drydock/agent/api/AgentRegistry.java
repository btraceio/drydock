package app.drydock.agent.api;

import app.drydock.agent.spi.AgentProvider;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Discovers {@link AgentProvider}s (via {@link ServiceLoader}), inits each with
 * the shared {@link AgentContext}, caches availability, remote-capability, and
 * subagent-capability once, and resolves the default agent for a new session.
 * Availability is computed off the UI thread by the caller of {@link #create}
 * (construction probes {@code locateExecutable}, which may block on
 * filesystem I/O); remote-capability and subagent-capability come from
 * {@link AgentProvider#supportsRemote()} and
 * {@link AgentProvider#supportsSubagents()}, which are cheap and non-blocking
 * by contract, so they impose no such requirement. Every other reader (e.g.
 * the UI building a picker or a prompt) only ever reads the cached maps, so
 * it never needs to probe -- and never blocks the UI thread -- to know
 * whether an agent is available, remote-capable, or subagent-capable.
 */
public final class AgentRegistry {

    private static final Logger LOG = System.getLogger(AgentRegistry.class.getName());

    private final Map<AgentKind, AgentProvider> providers = new EnumMap<>(AgentKind.class);
    private final Map<AgentKind, Boolean> availability = new EnumMap<>(AgentKind.class);
    private final Map<AgentKind, Boolean> remoteCapability = new EnumMap<>(AgentKind.class);
    private final Map<AgentKind, Boolean> subagentCapability = new EnumMap<>(AgentKind.class);
    private final Map<AgentKind, Optional<SphinxReviewSupport>> sphinxReviewCapability = new EnumMap<>(AgentKind.class);
    private final Map<AgentKind, List<String>> modelSuggestionsCache = new EnumMap<>(AgentKind.class);

    /** Discovers providers via ServiceLoader. Call off the UI thread (probes executables). */
    public static AgentRegistry create(AgentContext ctx) {
        List<AgentProvider> discovered = new ArrayList<>();
        for (AgentProvider provider : ServiceLoader.load(AgentProvider.class)) {
            discovered.add(provider);
        }
        return new AgentRegistry(discovered, ctx);
    }

    /**
     * Discovers providers via {@link ServiceLoader} restricted to {@code loader}.
     * Under an IDE plugin the thread-context class loader is the application
     * loader, which cannot see the plugin's own {@code META-INF/services}
     * registrations, so plugin glue must pass its own class loader (e.g.
     * {@code AgentRegistry.class.getClassLoader()}); {@link #create(AgentContext)}
     * keeps the thread-context-class-loader semantics of {@link #create(AgentContext)}.
     * Call off the UI thread (probes executables).
     */
    public static AgentRegistry create(AgentContext ctx, ClassLoader loader) {
        List<AgentProvider> discovered = new ArrayList<>();
        for (AgentProvider provider : ServiceLoader.load(AgentProvider.class, loader)) {
            discovered.add(provider);
        }
        return new AgentRegistry(discovered, ctx);
    }

    /** For tests/callers that want to hand-pick providers instead of discovering them via {@link ServiceLoader}. */
    public AgentRegistry(List<AgentProvider> discovered, AgentContext ctx) {
        for (AgentProvider provider : discovered) {
            if (providers.containsKey(provider.kind())) {
                LOG.log(Level.WARNING, "Duplicate provider for {0}; keeping the first", provider.kind());
                continue;
            }
            provider.init(ctx);
            providers.put(provider.kind(), provider);
            boolean available;
            try {
                available = provider.locateExecutable().isPresent();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, () -> "Availability probe failed for " + provider.kind() + ": " + e);
                available = false;
            }
            availability.put(provider.kind(), available);
            boolean remote;
            try {
                remote = provider.supportsRemote();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, () -> "Remote-capability check failed for " + provider.kind() + ": " + e);
                remote = false;
            }
            remoteCapability.put(provider.kind(), remote);
            boolean subagents;
            try {
                subagents = provider.supportsSubagents();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, () -> "Subagent-capability check failed for " + provider.kind() + ": " + e);
                subagents = false;
            }
            subagentCapability.put(provider.kind(), subagents);
            Optional<SphinxReviewSupport> sphinx;
            try {
                sphinx = provider.sphinxReview();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, () -> "Sphinx plugin probe failed for " + provider.kind() + ": " + e);
                sphinx = Optional.empty();
            }
            sphinxReviewCapability.put(provider.kind(), sphinx);
        }
    }

    public List<Agent> agents() {
        List<Agent> agents = new ArrayList<>();
        for (AgentKind kind : AgentKind.preferenceOrder()) {
            AgentProvider provider = providers.get(kind);
            if (provider != null) {
                agents.add(new RegisteredAgent(provider, availability.getOrDefault(kind, false)));
            }
        }
        return agents;
    }

    public Optional<AgentProvider> provider(AgentKind kind) {
        return Optional.ofNullable(providers.get(kind));
    }

    /**
     * The model ids {@code kind}'s CLI can be launched with, per
     * {@link AgentProvider#modelSuggestions()}. May block (Pi spawns a
     * {@code pi --list-models} subprocess), so callers MUST run this off the
     * EDT. A non-empty catalog is cached for the registry's lifetime (a stale
     * catalog is a suggestion, never a whitelist). An empty or failed probe is
     * NOT cached and is retried on the next call, because a transient failure
     * (e.g. a {@code pi --list-models} timeout) surfaces as an empty list.
     */
    public synchronized List<String> modelSuggestions(AgentKind kind) {
        List<String> cached = modelSuggestionsCache.get(kind);
        if (cached != null) {
            return cached;
        }
        Optional<AgentProvider> provider = provider(kind);
        if (provider.isEmpty()) {
            return List.of();
        }
        List<String> found;
        try {
            found = List.copyOf(provider.get().modelSuggestions());
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, () -> "Model catalog probe failed for " + kind + ": " + e);
            return List.of();   // not cached: the next call retries
        }
        if (!found.isEmpty()) {
            modelSuggestionsCache.put(kind, found);
        }
        return found;
    }

    /**
     * The model a new session on {@code kind} starts on when the repository
     * has no last-used model for it, per
     * {@link AgentProvider#defaultModelSuggestion()}. Read from the
     * provider's {@code init} snapshot -- never a probe -- so unlike
     * {@link #modelSuggestions} this is EDT-safe and uncached.
     */
    public Optional<String> defaultModel(AgentKind kind) {
        return provider(kind).flatMap(AgentProvider::defaultModelSuggestion);
    }

    /**
     * Resolves {@code kind}'s provider and returns the launch command its
     * {@link AgentProvider#buildCreateCommand} would produce for {@code ctx}
     * -- used by the UI to preview the actual command without importing the
     * {@code spi} layer itself. May block on capability probing, same as
     * {@link AgentProvider#buildCreateCommand}; callers should run this off
     * the UI thread.
     *
     * @return the built command, or a bracketed placeholder describing why
     *         none is available (no provider for {@code kind}, or the plan
     *         is unsupported for this context, e.g. remote unsupported)
     */
    public String previewCreateCommand(AgentKind kind, CreateContext ctx) {
        Optional<AgentProvider> provider = provider(kind);
        if (provider.isEmpty()) {
            return "(no provider for " + kind.persistedName() + ")";
        }
        LaunchPlan plan = provider.get().buildCreateCommand(ctx);
        return plan.supported() ? plan.command() : "(unsupported for this context)";
    }

    public Optional<ConversationSource> conversations(AgentKind kind) {
        return provider(kind).flatMap(AgentProvider::conversations);
    }

    public Optional<ActivityReporter> activity(AgentKind kind) {
        return provider(kind).flatMap(AgentProvider::activity);
    }

    public Optional<SessionIdDiscovery> idDiscovery(AgentKind kind) {
        return provider(kind).flatMap(AgentProvider::idDiscovery);
    }

    public boolean isAvailable(AgentKind kind) {
        return availability.getOrDefault(kind, false);
    }

    /**
     * Whether {@code kind}'s provider can actually route an eval session's
     * traffic to the eval account. Delegates to the provider's cached
     * {@link app.drydock.agent.spi.AgentProvider#evalAvailable()}; safe to
     * read on the UI thread.
     */
    public boolean evalAvailable(AgentKind kind) {
        return provider(kind).map(AgentProvider::evalAvailable).orElse(false);
    }

    /**
     * Whether a read-only session on {@code kind} is actually held to reading,
     * per {@link app.drydock.agent.spi.AgentProvider#enforcesReadOnly()}.
     * Delegates live rather than caching at construction like
     * {@link #supportsRemote}: a provider whose flag comes from a {@code
     * --help} probe only learns the answer once that probe lands, and a value
     * frozen at construction would read "not enforced" for the whole run.
     * Safe on the UI thread -- the provider returns an in-memory snapshot.
     */
    public boolean enforcesReadOnly(AgentKind kind) {
        return provider(kind).map(AgentProvider::enforcesReadOnly).orElse(false);
    }

    /**
     * When the eval session's auth token expires, for display only. Delegates
     * to the provider; safe to read on the UI thread (it reads an in-memory
     * snapshot, no I/O).
     */
    public Optional<Instant> evalTokenExpiry(AgentKind kind, String sessionKey) {
        return provider(kind).flatMap(p -> p.evalTokenExpiry(sessionKey));
    }

    /**
     * Whether {@code kind}'s provider reports remote-session support, per
     * {@link app.drydock.agent.spi.AgentProvider#supportsRemote()}. Cached
     * at construction time (alongside {@link #isAvailable}) so callers never
     * need to re-probe -- and, in particular, so the UI can read this
     * synchronously off the UI thread without triggering a process spawn.
     */
    public boolean supportsRemote(AgentKind kind) {
        return remoteCapability.getOrDefault(kind, false);
    }

    /**
     * Whether {@code kind}'s provider can dispatch a subagent, per
     * {@link app.drydock.agent.spi.AgentProvider#supportsSubagents()}.
     * Cached at construction alongside {@link #supportsRemote}, so the UI
     * reads it on the UI thread without a process spawn.
     */
    public boolean supportsSubagents(AgentKind kind) {
        return subagentCapability.getOrDefault(kind, false);
    }

    /**
     * How {@code kind}'s harness reaches the sphinx review plugin, per
     * {@link app.drydock.agent.spi.AgentProvider#sphinxReview()}. Probed by
     * the provider at init and cached here at construction alongside {@link
     * #supportsSubagents}, so the UI reads it on the EDT without I/O. Empty
     * when the plugin is not installed (or the provider has no way to reach
     * it).
     */
    public Optional<SphinxReviewSupport> sphinxReview(AgentKind kind) {
        return sphinxReviewCapability.getOrDefault(kind, Optional.empty());
    }

    /**
     * Resolves the pre-selected default: the repo's last-used agent if still
     * available, else the first available agent in preference order, else empty
     * (no agent CLI found).
     */
    public Optional<AgentKind> resolveDefault(Optional<AgentKind> repoLastUsed) {
        return resolveDefault(repoLastUsed, false);
    }

    /**
     * As {@link #resolveDefault(Optional)}, but when {@code requireRemote} is
     * true, agents that don't report {@link #supportsRemote} are skipped
     * entirely -- used when the target repository is remote, so only
     * remote-capable agents are ever offered as the default.
     */
    public Optional<AgentKind> resolveDefault(Optional<AgentKind> repoLastUsed, boolean requireRemote) {
        if (repoLastUsed.isPresent() && isAvailable(repoLastUsed.get())
                && (!requireRemote || supportsRemote(repoLastUsed.get()))) {
            return repoLastUsed;
        }
        for (AgentKind kind : AgentKind.preferenceOrder()) {
            if (isAvailable(kind) && (!requireRemote || supportsRemote(kind))) {
                return Optional.of(kind);
            }
        }
        return Optional.empty();
    }

    private record RegisteredAgent(AgentProvider provider, boolean available) implements Agent {
        @Override public AgentKind kind() { return provider.kind(); }
        @Override public String displayName() { return provider.displayName(); }
        @Override public boolean isAvailable() { return available; }
        @Override public String describeSearched() { return provider.describeSearched(); }
    }
}
