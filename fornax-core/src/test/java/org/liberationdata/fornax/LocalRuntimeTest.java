package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.PullListener;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** The state the in-process providers share, and its settings: no native library, no network. */
class LocalRuntimeTest {
    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
    }

    LocalRuntime.Settings settings(List<String> models) {
        return new LocalRuntime.Settings(hub(), 1L << 30, null, 2048, 1, models, false, LocalRuntime.EMBEDDINGS,
                LocalModels.Wording.IN_PROCESS, PullListener.NONE, logged::add);
    }

    Path chatGguf(String name) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf("general.architecture", "qwen3"));
    }

    /**
     * What every in-process provider had before there was a choice, and so what {@code Fornax.open()} still has: the
     * server's default budget and idle timeout, llama.cpp's chat context and one slot, no models of its own, downloads
     * on first use, the embedding model fornax-llama knows by name, and refusals worded for an application.
     */
    @Test
    void theDefaultsAreWhatTheProvidersAlwaysHad() {
        FornaxHub hub = hub();
        var d = LocalRuntime.Settings.defaults(hub);
        assertSame(hub, d.hub());
        assertEquals(24L << 30, d.budgetBytes());
        assertEquals(ModelPool.DEFAULT_BUDGET_BYTES, d.budgetBytes());
        assertEquals(Duration.ofMinutes(15), d.idleTimeout());
        assertEquals(8192, d.contextSize());
        assertEquals(1, d.parallel());
        assertEquals(List.of(), d.models());
        assertTrue(d.allowDownloads());
        assertEquals(Map.of("qwen3-embedding-0.6b", "Qwen/Qwen3-Embedding-0.6B-GGUF:Qwen3-Embedding-0.6B-Q8_0.gguf"), d.embeddings());
        assertSame(LocalModels.Wording.IN_PROCESS, d.wording());
        assertEquals(FornaxHub.standard().cacheRoot(), LocalRuntime.Settings.defaults().hub().cacheRoot(), "the standard hub");
    }

    /** A bad setting fails when the runtime is made, as a server's flag does, not on the first request. */
    @Test
    void refusesSettingsNoModelCouldLoadWith() {
        var d = settings(List.of());
        assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 0, null, 2048, 1, List.of(), false,
                Map.of(), d.wording(), d.pulls(), d.log()), "no budget");
        assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 1, null, -1, 1, List.of(), false,
                Map.of(), d.wording(), d.pulls(), d.log()), "a negative context");
        assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 1, null, 2048, 0, List.of(), false,
                Map.of(), d.wording(), d.pulls(), d.log()), "no slots");
        var e = assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 1, null, 0, 2, List.of(),
                false, Map.of(), d.wording(), d.pulls(), d.log()));
        assertEquals("parallel needs each slot's context size: set contextSize (not 0)", e.getMessage());
        assertThrows(NullPointerException.class, () -> new LocalRuntime.Settings(null, 1, null, 2048, 1, List.of(), false,
                Map.of(), d.wording(), d.pulls(), d.log()));
        var models = new java.util.ArrayList<>(List.of("qwen3-4b"));
        var s = settings(models);
        models.add("kokoro");
        assertEquals(List.of("qwen3-4b"), s.models(), "copied: the caller's list can't change it after");
    }

    /** The first provider makes the default one; a server's, put there before, is the one every provider gets. */
    @Test
    void aSharedStateHasOneRuntimeTheDefaultUnlessOneWasPutThere() {
        try (var fornax = new SharedState()) {
            LocalRuntime made = LocalRuntime.in(fornax);
            assertSame(made, LocalRuntime.in(fornax));
            assertEquals(LocalRuntime.Settings.DEFAULT_CONTEXT, made.settings().contextSize());
        }
        var server = new SharedState();
        var own = new LocalRuntime(settings(List.of()));
        server.put(LocalRuntime.class, own);
        assertSame(own, LocalRuntime.in(server));
        assertFalse(own.closed());
        server.close();
        assertTrue(own.closed(), "closed with the state it was put in");
        assertThrows(IllegalStateException.class, () -> own.pool().acquire("k", 1, () -> () -> {}));
    }

    /** Its {@link LocalModels} has its settings: a server's runtime refuses what a server would, as it would word it. */
    @Test
    void findsModelsWithItsSettings() {
        try (var r = new LocalRuntime(settings(List.of()))) {
            var e = assertThrows(UnknownModelException.class, () -> r.models().find("qwen3-4b", Capability.CHAT, false));
            assertTrue(e.getMessage().contains("Download it first: fornax pull qwen3-4b"), e.getMessage());
            assertEquals(Capability.EMBEDDING, r.models().use("qwen3-embedding-0.6b"));
        }
    }

    /**
     * warm() loads the models it was started with through the lease each use's provider registered, leaving them in
     * the pool, and says how long each took.
     */
    @Test
    void warmLoadsEachConfiguredModelThroughItsUsesLease() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var r = new LocalRuntime(settings(List.of(path)))) {
            List<Found> leased = new CopyOnWriteArrayList<>();
            r.leases(Capability.CHAT, f -> {
                leased.add(f);
                return r.models().lease(f, 0, 1, x -> () -> {});
            });
            r.leases(Capability.CHAT, f -> { throw new AssertionError("the first registered for a use keeps it"); });
            assertEquals(Set.of(Capability.CHAT), r.leasable());
            r.warm();
            assertEquals(1, leased.size());
            assertEquals(path, leased.getFirst().id());
            assertEquals(Capability.CHAT, leased.getFirst().use());
            assertTrue(r.pool().entries().getFirst().loaded(), "left loaded in the pool");
            assertTrue(logged.stream().anyMatch(s -> s.startsWith("loaded " + path + " in ")), logged.toString());
        }
    }

    /** A model whose use no provider here runs fails the start, rather than every request for it after. */
    @Test
    void warmRefusesAModelNoProviderHereRuns() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var r = new LocalRuntime(settings(List.of(path)))) {
            r.leases(Capability.TRANSCRIPTION, f -> { throw new AssertionError("not for chat"); });
            var e = assertThrows(IllegalStateException.class, r::warm);
            assertEquals(path + " is for chat, which no engine module here runs", e.getMessage());
        }
    }

    /** Nothing to warm: nothing found, nothing leased. */
    @Test
    void warmWithNoModelsDoesNothing() {
        try (var r = new LocalRuntime(settings(List.of()))) {
            r.warm();
            assertEquals(List.of(), r.pool().entries());
        }
    }
}
