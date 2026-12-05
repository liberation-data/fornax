package org.liberationdata.fornax;

import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.UnsupportedCapabilityException;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelRef;
import org.liberationdata.fornax.hub.ModelReferences;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.PullListener;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * The part of an engine module's in-process provider ({@link LocalProvider}, for fornax-api's {@code Fornax}) that
 * doesn't depend on the engine, so each engine's provider is only how it loads, calls and stops its model: finding a
 * model by name with {@link LocalModels}, which models it opens and lists, the pool they share, calls cut off by
 * {@code close()}, and async calls off the caller's thread.
 *
 * <p><b>One pool per {@code Fornax}.</b> The providers of one {@code Fornax} keep their models in one {@link ModelPool},
 * so a chat model and a whisper model loaded side by side count against one budget, and the least recently used of
 * either is unloaded to make room. The pool is state the {@code Fornax} owns ({@link LocalProvider.Shared}): made by
 * the first provider to ask, given to the others, and closed by the {@code Fornax} after every provider, which unloads
 * the models. Another {@code Fornax}, even with the same configuration, has its own. Its budget and idle timeout are
 * the server's defaults ({@link ModelPool#DEFAULT_BUDGET_BYTES}, {@link ModelPool#DEFAULT_IDLE_TIMEOUT}).
 *
 * <p><b>Downloads.</b> A model not downloaded is downloaded on its first call, as an engine's constructor does for a
 * catalogue alias or a reference ({@code new LlamaModel("qwen3-4b")}): {@code Fornax.open} names models the same way,
 * so it fetches them the same way, logging the download to {@code System.Logger} {@code org.liberationdata.fornax.hub}.
 * Opening one fetches nothing.
 *
 * <p>Its failures are fornax-api's: a name it doesn't run is {@code open} returning null (for {@code Fornax} to try the
 * next provider), a request about a model that is there an {@link IllegalArgumentException}, the Hub or the disk
 * failing an {@link java.io.UncheckedIOException}, and a call after {@code close()}, or one it cut off, an
 * {@link IllegalStateException}.
 */
public abstract class InProcessProvider implements LocalProvider {

    /** The pool, and the threads async calls wait on, of every provider of one {@code Fornax}: its shared state. */
    static final class Runtime implements AutoCloseable {
        final ModelPool pool = new ModelPool(ModelPool.DEFAULT_BUDGET_BYTES, ModelPool.DEFAULT_IDLE_TIMEOUT);
        /**
         * Platform threads: one waits for a lease (the model may be loading, or in another call) and then for the
         * engine, and on JDK 22 and 23 a virtual thread waiting on a monitor pins its carrier.
         */
        final ExecutorService executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fornax-in-process");
            t.setDaemon(true);
            return t;
        });

        /** Whether its {@code Fornax} has closed it: its pool takes no more leases. */
        boolean closed() { return executor.isShutdown(); }

        /** Unloads every model, once the calls holding them (which their providers stopped) give them back. */
        @Override public void close() {
            executor.shutdownNow();
            pool.close();
        }
    }

    private final Runtime runtime;
    private final FornaxHub hub;
    private final LocalModels models;
    private final Set<Capability> capabilities;
    /** What it finds models for: its traits that are {@link LocalModels#USES}. */
    private final Set<Capability> uses;
    /** The embedding models it knows by name, to their references. */
    private final Map<String, String> embeddings;
    /** For each call under way, what stops it: {@link #close} runs them all. */
    private final Set<Runnable> running = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /**
     * @param shared       its {@code Fornax}'s shared state ({@link Factory#create}): its providers share one pool
     * @param capabilities every trait it can run, whatever the model ({@link LocalProvider#capabilities})
     * @param embeddings   the embedding models it knows by name, each to its {@code org/name:file} reference
     * @param hub          where models are found and downloaded ({@link FornaxHub#standard()} but in tests)
     */
    protected InProcessProvider(Shared shared, Set<Capability> capabilities, Map<String, String> embeddings,
                                FornaxHub hub) {
        this.capabilities = Collections.unmodifiableSet(EnumSet.copyOf(capabilities));
        EnumSet<Capability> u = EnumSet.copyOf(capabilities);
        u.retainAll(LocalModels.USES);
        this.uses = Collections.unmodifiableSet(u);
        this.embeddings = Map.copyOf(embeddings);
        this.hub = Objects.requireNonNull(hub, "hub");
        this.runtime = shared.get(Runtime.class, Runtime::new);
        System.Logger log = System.getLogger(getClass().getName());
        this.models = new LocalModels(hub, runtime.pool, List.of(), true, embeddings, PullListener.logging(),
                s -> log.log(System.Logger.Level.INFO, s), LocalModels.Wording.IN_PROCESS);
    }

    // ---- what the engine module provides ----

    /** The handle for a model this provider runs, by the name it was opened with, with these traits ({@link #traits}). */
    protected abstract Model model(String id, Set<Capability> traits);

    /** Loads a model found for its use ({@link Found#use()}): {@link LocalModels#lease} calls it, at most once a key. */
    protected abstract AutoCloseable load(Found found);

    /** Stops what {@code model} is doing, from another thread: {@link #close} calls it for each call under way. */
    protected abstract void stop(AutoCloseable model);

    // ---- LocalProvider ----

    @Override public final Set<Capability> capabilities() { return capabilities; }

    /**
     * The model by this name if it is one of the uses this provider runs, else null: a name that names nothing here
     * (a path with no file there too), or something another engine runs. Nothing is loaded or downloaded: only a
     * catalogue alias, a reference's form and a path's file (its header, for what it is) are looked at.
     *
     * @throws IllegalArgumentException for a model of its kind that it can't run (Qwen3-ASR for transcription)
     */
    @Override public final Model open(String id) {
        checkOpen();
        if (ModelReferences.isPath(id) && models.onDisk(id).isEmpty()) return null;   // no file there: names nothing
        Capability use = models.use(id);
        if (!uses.contains(use)) return null;
        Found f;
        try { f = models.find(id, use, false); }
        catch (UnknownModelException e) { return null; }
        return model(id, traits(use, f.set()));
    }

    /**
     * The models it would run without a download: those loaded now, the catalogue's downloaded models for its uses,
     * and its embedding models known by name that are downloaded, as Fornax4j Server lists its own.
     */
    @Override public List<ModelInfo> models() {
        checkOpen();
        Map<String, ModelInfo> out = new LinkedHashMap<>();
        for (var e : runtime.pool.entries()) {
            int colon = e.key().indexOf(':');
            Capability use = Capability.valueOf(e.key().substring(0, colon));
            String id = e.key().substring(colon + 1);
            // another provider of this Fornax may have loaded it: its catalogue set, not this one's finds
            if (e.loaded() && uses.contains(use))
                out.putIfAbsent(id, new ModelInfo(id, traits(use, ModelCatalog.byName(id).orElse(null))));
        }
        for (ModelSet m : ModelCatalog.all()) {
            if (out.containsKey(m.id()) || !ModelCatalog.hasServerEndpoint(m.kind()) || !LocalModels.served(m)) continue;
            Capability use = LocalModels.use(m.id(), Optional.empty());
            if (uses.contains(use) && hub.status(m).available()) out.put(m.id(), new ModelInfo(m.id(), traits(use, m)));
        }
        if (uses.contains(Capability.EMBEDDING)) {
            for (var e : embeddings.entrySet()) {
                ModelRef r = ModelRef.parse(e.getValue());
                if (!out.containsKey(e.getKey()) && hub.find(r.repo(), r.tag()).isPresent())
                    out.put(e.getKey(), new ModelInfo(e.getKey(), Set.of(Capability.EMBEDDING)));
            }
        }
        return List.copyOf(out.values());
    }

    /**
     * Cuts off the calls under way, as a server's connections are; the pool, and the models in it, close with the
     * {@code Fornax}, after every provider. Calls after it, and those it cut off, fail with "this Fornax is closed".
     */
    @Override public final void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        RuntimeException first = null;
        for (Runnable stop : running) {
            try { stop.run(); }
            catch (RuntimeException e) { if (first == null) first = e; else first.addSuppressed(e); }
        }
        if (first != null) throw first;
    }

    // ---- for the handles ----

    /**
     * A model's traits for a use: a vision model's chat takes images too. The same as Fornax4j Server lists, so a
     * model has the same traits in-process as on a server.
     */
    protected static Set<Capability> traits(Capability use, ModelSet set) {
        if (use == Capability.CHAT && set != null && set.kind() == ModelSet.Kind.VISION)
            return EnumSet.of(Capability.CHAT, Capability.VISION);
        return EnumSet.of(use);
    }

    /**
     * {@code work} on the model by this name, found for {@code use} (downloaded first if it isn't yet) and leased from
     * the pool (loaded first if it isn't), on the calling thread. A call {@link #close} cuts off fails with "this
     * Fornax is closed", whatever the engine gave back.
     *
     * @throws IllegalStateException if this provider is closed, or closes during the call
     */
    protected final <M extends AutoCloseable, R> R call(String id, Capability use, Function<? super M, ? extends R> work) {
        checkOpen();
        ModelPool.Lease<AutoCloseable> leased;
        try { leased = models.lease(models.find(id, use, true), 0, 1, this::load); }
        catch (RuntimeException e) {   // the Fornax closed while it downloaded: its pool refuses the lease
            if (closed || runtime.closed()) throw closed(e);
            throw e;
        }
        try (ModelPool.Lease<AutoCloseable> lease = leased) {
            @SuppressWarnings("unchecked") M model = (M) lease.model();
            Runnable stop = () -> stop(model);
            running.add(stop);
            try {
                checkOpen();   // closed while it loaded: close() stopped only what was running then
                R r = work.apply(model);
                checkOpen();   // stopped by close(): what it gave back is cut short
                return r;
            } catch (RuntimeException e) {
                if (closed) throw closed(e);
                throw e;
            } finally { running.remove(stop); }
        }
    }

    /**
     * {@link #call} off the calling thread, on a thread of the pool's own. A future cancelled before the call starts
     * loads nothing; {@code work} gets the future too, to stop the engine when it is cancelled during the call. The
     * future fails as {@link #call} does, with the exception itself rather than a {@code CompletionException}.
     *
     * @throws IllegalStateException if this provider is closed
     */
    protected final <M extends AutoCloseable, R> CompletableFuture<R> callAsync(String id, Capability use,
            BiFunction<? super M, CompletableFuture<R>, ? extends R> work) {
        checkOpen();
        CompletableFuture<R> out = new CompletableFuture<>();
        try {
            runtime.executor.execute(() -> {
                if (out.isDone()) return;   // cancelled before it started
                try { out.complete(this.<M, R>call(id, use, m -> work.apply(m, out))); }
                catch (Throwable t) { out.completeExceptionally(t); }
            });
        } catch (RejectedExecutionException e) { throw closed(e); }   // the Fornax closed since checkOpen
        return out;
    }

    private void checkOpen() {
        if (closed || runtime.closed()) throw new IllegalStateException("this Fornax is closed");
    }

    private static IllegalStateException closed(Exception cause) {
        if (cause instanceof IllegalStateException e && "this Fornax is closed".equals(e.getMessage())) return e;
        return new IllegalStateException("this Fornax is closed", cause);
    }

    /** The pool its models are kept in: shared by the providers of its {@code Fornax}. */
    final ModelPool pool() { return runtime.pool; }

    /**
     * A model as a provider's {@link #model} gives it: its name and traits, for the engine's handle to extend with the
     * capability interfaces it implements.
     */
    protected abstract static class Handle implements Model {
        private final String id;
        private final Set<Capability> traits;

        protected Handle(String id, Set<Capability> traits) {
            this.id = Objects.requireNonNull(id, "id");
            this.traits = Collections.unmodifiableSet(EnumSet.copyOf(traits));
        }

        @Override public final String id() { return id; }

        @Override public final Set<Capability> capabilities() { return traits; }

        /**
         * Refuses a call its traits don't allow, as {@link Model#as} refuses the interface: for a handle cast rather
         * than given by {@code as}, as it implements every interface its engine has.
         */
        protected final void need(Capability c) {
            if (!traits.contains(c)) throw new UnsupportedCapabilityException(id, c, traits);
        }

        @Override public String toString() { return getClass().getSimpleName() + "[" + id + ", " + traits + "]"; }
    }
}
