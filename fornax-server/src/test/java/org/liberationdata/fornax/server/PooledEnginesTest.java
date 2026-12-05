package org.liberationdata.fornax.server;

import org.liberationdata.fornax.hub.ModelFacts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.ModelPool;
import org.liberationdata.fornax.UnknownModelException;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.PullListener;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Which models a request may name: by default those the server was started with and catalogue models already
 * downloaded; with allowDownloads, any. The hub is offline over an empty cache, so nothing is downloaded or loaded.
 */
class PooledEnginesTest {
    static final String REF = "someone/some-model-GGUF:Q4_K_M";
    @TempDir Path dir;

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).build();
    }

    PooledEngines engines(boolean allowDownloads, String... models) {
        return new PooledEngines(hub(), new ModelPool(1L << 30, null), List.of(models), 0, 1, PullListener.NONE, s -> {}, allowDownloads);
    }

    private Path gguf(String name, Object... header) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf(header));
    }

    private static String listedKind(PooledEngines e, String id) {
        return e.models().stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow(() -> new AssertionError(id)).kind();
    }

    /** Listed and picked by default as an embedding model by its header (LocalModelsTest has the rules). */
    @Test void aModelsHeaderSaysWhetherItIsForEmbeddings() throws Exception {
        String bge = gguf("bge-m3-Q8_0.gguf", "general.architecture", "bert", "bert.pooling_type", 2L).toString();
        String reranker = gguf("embed-reranker.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L).toString();
        String chat = gguf("qwen3-0.6b.gguf", "general.architecture", "qwen3").toString();
        String silent = gguf("old-embed.gguf", "general.architecture", "nomic-bert").toString();
        try (var e = engines(false, chat, bge, reranker, silent)) {
            assertEquals("embedding", listedKind(e, bge));
            assertEquals(bge, e.defaultModel(Capability.EMBEDDING));
            assertEquals("chat", listedKind(e, reranker), "a reranker isn't an embedding model, whatever its name");
            assertEquals("chat", listedKind(e, chat));
            assertEquals("embedding", listedKind(e, silent), "no pooling type: the name decides, as before");
        }
    }

    /** Listed by a reference's header once it is in the cache; until then by its name, as there's nothing to read. */
    @Test void aReferenceIsReadOnceItIsDownloaded() throws Exception {
        String ref = "someone/bge-m3-GGUF:Q8_0";
        try (var e = engines(false, ref)) {
            assertEquals("chat", listedKind(e, ref), "not downloaded: its name says chat");
        }
        String commit = "c".repeat(40);
        Path repo = dir.resolve("hf/models--someone--bge-m3-GGUF");
        Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Files.write(repo.resolve("snapshots/" + commit + "/bge-m3-Q8_0.gguf"),
                GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        try (var e = engines(false, ref)) {
            assertEquals("embedding", listedKind(e, ref));
        }
    }

    /**
     * A reference on a branch, whose file the cache alone can't name: warm reads the header of the file it fetched, and
     * loads it for what that says, not for its name.
     */
    @Test void warmReadsTheHeaderOfTheFileItFetched() throws Exception {
        String ref = "someone/bge-m3-GGUF@main:Q8_0";
        String commit = "c".repeat(40);
        Path snapshot = dir.resolve("hf/models--someone--bge-m3-GGUF/snapshots/" + commit);
        Files.createDirectories(snapshot);
        byte[] header = GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L);
        Files.write(snapshot.resolve("bge-m3-Q8_0.gguf"), header);
        // the Hub names main's commit, whose file is already here
        var api = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/", x -> {
            byte[] body = ("{\"sha\":\"" + commit + "\",\"siblings\":[{\"rfilename\":\"bge-m3-Q8_0.gguf\",\"size\":" + header.length + "}]}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length);
            try (x) { x.getResponseBody().write(body); }
        });
        api.start();
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false).token(null)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + api.getAddress().getPort())).build();
        List<String> logged = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var e = new PooledEngines(hub, new ModelPool(1L << 30, null), List.of(ref), 0, 1, PullListener.NONE, logged::add, false)) {
            assertEquals(Capability.CHAT, e.use(ref), "before: its name says chat");
            try { e.warm(); } catch (RuntimeException | LinkageError notAModel) { /* a header alone doesn't load */ }
            assertTrue(logged.contains("loading " + ref + " for embeddings"), logged.toString());
            assertEquals(Capability.EMBEDDING, e.use(ref));
            assertEquals("embedding", listedKind(e, ref));
        } finally { api.stop(0); }
    }

    /** Neither a token nor where it is kept reaches whoever asks for a model, however the token is malformed. */
    @Test void aRefusedTokenIsNotRepeated() {
        for (String token : List.of("hf_secret\nhf_other", "\ufeffhf_secret")) unsendable(token);
    }

    private void unsendable(String token) {
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(false).endpoint(java.net.URI.create("http://127.0.0.1:9")).token(token, "/home/someone/private/token").build();
        try (var e = new PooledEngines(hub, new ModelPool(1L << 30, null), List.of(REF, "qwen3-4b"), 0, 1, PullListener.NONE, s -> {}, false)) {
            for (String model : List.of(REF, "qwen3-4b")) {   // a reference, and a catalogue model
                ApiError x = assertThrows(ApiError.class, () -> e.chat(model, "{}", false, null, new Engines.Stopper()), model);
                assertEquals(500, x.status, model);
                String sent = x.body().toString();
                assertTrue(sent.contains("can't be sent"), sent);
                assertFalse(sent.contains("hf_secret") || sent.contains("hf_other") || sent.contains("/home/someone"), sent);
            }
        }
    }

    static ApiError notServed(org.junit.jupiter.api.function.Executable call) {
        ApiError e = assertThrows(ApiError.class, call);
        assertEquals(404, e.status, e.getMessage());
        assertEquals("model_not_found", e.code);
        assertTrue(e.getMessage().contains("--allow-downloads"), e.getMessage());
        return e;
    }

    @Test void byDefaultARequestCantNameAModelToDownload() throws Exception {
        Path gguf = Files.write(dir.resolve("model.gguf"), new byte[]{0});
        try (var e = engines(false)) {
            notServed(() -> e.checkChat("qwen3-4b", false));
            notServed(() -> e.chat("qwen3-4b", "{}", false, null, new Engines.Stopper()));
            notServed(() -> e.checkChat(REF, false));
            notServed(() -> e.checkChat(gguf.toString(), false));
            notServed(() -> e.embed(e.defaultModel(Capability.EMBEDDING), List.of("a")));
            notServed(() -> e.embed(REF, List.of("a")));
            notServed(() -> e.images("flux2-klein", new Engines.ImageJob("p", 64, 64, 1, null, 0, 1)));
            notServed(() -> e.speak(e.defaultModel(Capability.SPEECH), "Hi", null, 0));
            assertThrows(ApiError.class, () -> e.checkChat("flux2-klein", false), "the wrong kind is still a 400");
            assertEquals(400, assertThrows(ApiError.class, () -> e.checkChat("flux2-klein", false)).status);
        }
    }

    /** A 400 whatever the model, one that isn't served included: nothing is looked up or loaded for it. */
    @Test void aVoiceThatIsAFileIsRefusedBeforeAnyModelIsLookedUp() {
        try (var e = engines(false)) {
            for (String model : new String[] {e.defaultModel(Capability.SPEECH), "voxcpm2", "no-such-model"})
                for (String voice : new String[] {"@/some/clip.wav", "@clip.wav", "@"}) {
                    ApiError x = assertThrows(ApiError.class, () -> e.speak(model, "Hi", voice, 0), model + " " + voice);
                    assertEquals(400, x.status, x.getMessage());
                    assertEquals("voice", x.param);
                }
        }
    }

    /** The model was asked for with --model, so it is served; it isn't there, so reaching it would be another error. */
    @Test void aPromptThatNamesAFileIsRefusedBeforeItsModelIsLoaded() {
        var set = ModelCatalog.byName("flux2-klein").orElseThrow();
        assertDoesNotThrow(() -> {
            for (var p : set.parts()) {
                Path f = dir.resolve("models").resolve(p.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, new byte[]{0});
            }
        });
        try (var e = engines(false)) {
            for (String prompt : new String[] {"a <image:/some/photo.png>", "<embedding:x>"}) {
                ApiError x = assertThrows(ApiError.class, () -> e.images("flux2-klein", new Engines.ImageJob(prompt, 64, 64, 1, null, 0, 1)));
                assertEquals(400, x.status, x.getMessage());
                assertEquals("prompt", x.param);
            }
        }
    }

    @Test void aModelsVoicesAreTheOnlyOnesPassedOn() {
        var kokoro = List.of("af_heart", "am_adam");
        assertEquals("am_adam", PooledEngines.voice("kokoro", kokoro, "am_adam"));
        assertEquals("af_heart", PooledEngines.voice("kokoro", kokoro, null));
        assertEquals("af_heart", PooledEngines.voice("kokoro", kokoro, "Alloy"));
        assertNull(PooledEngines.voice("voxcpm2", List.of(), null));
        assertNull(PooledEngines.voice("voxcpm2", List.of(), "alloy"));
        for (String v : new String[] {"nobody", "", " @clip.wav", "@clip.wav", "/some/clip.wav"}) {
            assertEquals("voice", assertThrows(ApiError.class, () -> PooledEngines.voice("kokoro", kokoro, v), v).param);
            ApiError x = assertThrows(ApiError.class, () -> PooledEngines.voice("voxcpm2", List.of(), v), v);
            assertEquals(400, x.status);
            assertEquals("voice", x.param);
            assertTrue(x.getMessage().contains("no voices"), x.getMessage());
        }
        // a model that named a voice like a file still couldn't have it passed on as one
        assertThrows(ApiError.class, () -> PooledEngines.voice("m", List.of("@clip.wav"), "@clip.wav"));
        assertThrows(ApiError.class, () -> PooledEngines.voice("m", List.of("@clip.wav"), null));
    }

    @Test void theModelsItWasStartedWithAndThoseDownloadedAreServed() throws Exception {
        try (var e = engines(false, "qwen3-4b", REF)) {
            e.checkChat("qwen3-4b", false);
            e.checkChat("Qwen3-4B", false);
            e.checkChat(REF, false);
        }
        var set = ModelCatalog.byName("qwen3-0.6b").orElseThrow();
        for (var p : set.parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[]{0});
        }
        try (var e = engines(false)) {
            e.checkChat("qwen3-0.6b", false);
            assertTrue(e.models().stream().anyMatch(m -> m.id().equals("qwen3-0.6b")));
            assertTrue(e.models().stream().allMatch(m -> m.facts().equals(ModelFacts.NONE)), "a file that isn't a GGUF says nothing");
            notServed(() -> e.checkChat("qwen3-4b", false));
        }
    }

    /** HF_ENDPOINT's user and password, which a Hub's failure named, aren't sent to a caller: a 404, and a 500. */
    @Test void aFailureOfTheHubDoesntSendTheEndpointsPassword() throws Exception {
        var answer = new java.util.concurrent.atomic.AtomicInteger(404);
        var fake = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        fake.createContext("/", x -> { x.getResponseHeaders().set("X-Error-Code", "RepoNotFound"); x.sendResponseHeaders(answer.get(), -1); x.close(); });
        fake.start();
        String password = "pa55-in-the-endpoint";
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false)
                .endpoint(java.net.URI.create("http://someone:" + password + "@127.0.0.1:" + fake.getAddress().getPort()))
                .retryDelay(java.time.Duration.ofMillis(1)).build();
        try (var e = new PooledEngines(hub, new ModelPool(1L << 30, null), List.of(), 0, 1, PullListener.NONE, s -> {}, true)) {
            for (int status : new int[]{404, 500}) {
                answer.set(status);
                ApiError a = assertThrows(ApiError.class, () -> e.embed(REF, List.of("a")));
                assertEquals(status, a.status, a.getMessage());
                assertFalse(a.getMessage().contains(password) || a.body().toString().contains(password), a.getMessage());
            }
        } finally {
            fake.stop(0);
        }
    }

    /**
     * A Hub address without a host doesn't stop the engines being made, or serving what is on disk; a request that needs
     * the Hub is refused with words that don't repeat the address.
     */
    @Test void anUnusableEndpointIsRefusedOnlyByARequestThatNeedsTheHub() throws Exception {
        String password = "pa55-in-the-endpoint";
        var set = ModelCatalog.byName("qwen3-0.6b").orElseThrow();
        for (var p : set.parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[]{0});
        }
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(false).endpoint(java.net.URI.create("someone:" + password + "@hub.example")).build();
        try (var e = new PooledEngines(hub, new ModelPool(1L << 30, null), List.of(), 0, 1, PullListener.NONE, s -> {}, true)) {
            assertTrue(e.models().stream().anyMatch(m -> m.id().equals("qwen3-0.6b")));
            e.checkChat("qwen3-0.6b", false);
            ApiError a = assertThrows(ApiError.class, () -> e.embed(REF, List.of("a")));
            assertEquals(400, a.status, a.getMessage());
            assertEquals("a Hub's URL has a host, as https://huggingface.co has", a.getMessage());
            assertFalse(a.body().toString().contains(password), a.body().toString());
        }
    }

    @Test void allowDownloadsLetsARequestNameAnyModel() {
        try (var e = engines(true)) {
            e.checkChat("qwen3-4b", false);
            e.checkChat(REF, false);
            // and it is downloaded: here the offline hub says it can't be
            ApiError a = assertThrows(ApiError.class, () -> e.chat("qwen3-4b", "{}", false, null, new Engines.Stopper()));
            assertEquals(500, a.status);
            assertTrue(a.getMessage().contains("HF_HUB_OFFLINE"), a.getMessage());
            ApiError b = assertThrows(ApiError.class, () -> e.embed(REF, List.of("a")));
            assertTrue(b.getMessage().contains("HF_HUB_OFFLINE"), b.getMessage());
        }
    }

    @Test void aModelThatWontDownloadAtStartClosesTheServer() throws Exception {
        var b = FornaxServer.builder().port(0).hub(hub()).model(REF).log(s -> {});
        var server = b.build();
        int port = server.port();
        var e = assertThrows(IllegalStateException.class, server::start);
        assertTrue(e.getMessage().contains("HF_HUB_OFFLINE"), e.getMessage());
        FornaxServer.builder().port(port).hub(hub()).log(s -> {}).build().close();   // the port is free again
    }

    @Test void aPromptLongerThanTheContextIsOpenAIsContextLengthError() {
        var e = (ApiError) PooledEngines.engineError(new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192"));
        assertEquals(400, e.status);
        assertEquals("context_length_exceeded", e.code);
        assertEquals("messages", e.param);
        assertEquals("prompt (9000 tokens) exceeds context 8192", e.getMessage());
        var schema = (ApiError) PooledEngines.engineError(new IllegalStateException("llama chat failed (rc=6): bad schema"));
        assertEquals(400, schema.status);
        assertNull(schema.code);
        var other = new IllegalStateException("llama chat failed (rc=3): llama_process failed: 1");
        assertSame(other, PooledEngines.engineError(other));
    }

    @Test void qwen3AsrIsRefusedForTranscriptionsWithTheWhisperModelsAndNotListed() throws Exception {
        try (var e = engines(true, "qwen3-4b")) {
            var refused = assertThrows(ApiError.class, () -> e.find("qwen3-asr-0.6b", Capability.TRANSCRIPTION, false));
            assertEquals(400, refused.status);
            assertTrue(refused.getMessage().contains("qwen3-asr-0.6b transcribes through llama.cpp, as text without word times"),
                    refused.getMessage());
            assertTrue(refused.getMessage().contains("transcription takes whisper-large-v3-turbo, whisper-base.en ("), refused.getMessage());
            var wrongKind = assertThrows(ApiError.class, () -> e.find("kokoro", Capability.TRANSCRIPTION, false));
            assertFalse(wrongKind.getMessage().contains("qwen3-asr"), wrongKind.getMessage());   // not offered where it's refused
        }
        // downloaded, it still isn't listed: the server can't run it
        Path snapshot = dir.resolve("hf/models--ggml-org--Qwen3-ASR-0.6B-GGUF/snapshots")
                .resolve(ModelCatalog.require("qwen3-asr-0.6b").parts().getFirst().primary().revision());   // the commit it's pinned to
        Files.createDirectories(snapshot);
        Files.writeString(snapshot.resolve("Qwen3-ASR-0.6B-Q8_0.gguf"), "x");
        Files.writeString(snapshot.resolve("mmproj-Qwen3-ASR-0.6B-Q8_0.gguf"), "x");
        assertTrue(hub().status(ModelCatalog.require("qwen3-asr-0.6b")).available());
        try (var e = engines(false)) {
            assertTrue(e.models().stream().noneMatch(m -> m.id().startsWith("qwen3-asr")), e.models().toString());
        }
    }

    /** Detection and segmentation models run from Java (fornax-onnx); downloaded, the server doesn't list them. */
    @Test void aDownloadedDetectionOrSegmentationModelIsNotListed() throws Exception {
        for (String id : List.of("grounding-dino-tiny", "sam2.1-tiny")) {
            var set = ModelCatalog.require(id);
            for (var part : set.parts()) {
                var src = part.primary();
                Path file = dir.resolve("hf/models--" + src.repo().replace("/", "--") + "/snapshots/" + src.revision()).resolve(src.file());
                Files.createDirectories(file.getParent());
                Files.writeString(file, "x");
            }
            assertTrue(hub().status(set).available(), id);
        }
        try (var e = engines(false)) {
            assertTrue(e.models().stream().noneMatch(m -> m.id().equals("grounding-dino-tiny") || m.id().startsWith("sam2")),
                    e.models().toString());
        }
    }

    /** A catalogue alias or the embedding model's name in another case is the same model, not a second one loaded. */
    @Test void aNameInAnotherCaseIsTheSameModel() {
        try (var e = engines(true, "QWEN3-EMBEDDING-0.6B", "Qwen3-4B")) {
            assertEquals("EMBEDDING:qwen3-embedding-0.6b", e.find("QWEN3-EMBEDDING-0.6B", Capability.EMBEDDING, false).key());
            assertEquals("EMBEDDING:qwen3-embedding-0.6b", e.find("qwen3-embedding-0.6b", Capability.EMBEDDING, false).key());
            assertEquals("CHAT:qwen3-4b", e.find("QWEN3-4B", Capability.CHAT, false).key());
            assertEquals("CHAT:" + REF.toUpperCase(java.util.Locale.ROOT), e.find(REF.toUpperCase(java.util.Locale.ROOT), Capability.CHAT, false).key(),
                    "a reference keeps its case");
            assertEquals(List.of("qwen3-embedding-0.6b", "qwen3-4b"), e.models().stream().map(Engines.Listed::id).limit(2).toList(),
                    "listed by their ids");
        }
    }

    @Test void withParallelAChatModelHasSlotsButAVisionModelAndEmbeddingsHaveOne() {
        try (var e = new PooledEngines(hub(), new ModelPool(1L << 30, null), List.of("qwen3-4b", "qwen3-vl-4b", REF), 2048, 4,
                PullListener.NONE, s -> {}, false)) {
            assertEquals(4, e.slots(e.find("qwen3-4b", Capability.CHAT, false)));
            assertEquals(4, e.slots(e.find(REF, Capability.CHAT, false)));
            assertEquals(1, e.slots(e.find("qwen3-vl-4b", Capability.CHAT, false)), "a model with slots takes no images");
            assertEquals(1, e.slots(e.find(REF, Capability.EMBEDDING, false)));
        }
        assertThrows(IllegalArgumentException.class, () -> new PooledEngines(hub(), new ModelPool(1L << 30, null), List.of(), 0, 4,
                PullListener.NONE, s -> {}, false), "slots need a context size each");
        assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().parallel(0));
        assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().parallel(257));
    }

    @Test void buildRefusesParallelWithoutAContextSizeBeforeStartingThePoolsReaper() {
        // a refused build is not closed by anyone: a model pool made first would leave its reaper thread running
        java.util.function.LongSupplier reapers = () -> Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("fornax-model-pool-reaper")).count();
        long before = reapers.getAsLong();
        var e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).hub(hub()).log(s -> {})
                .parallel(4).contextSize(0).build());
        assertTrue(e.getMessage().contains("contextSize"), e.getMessage());
        assertEquals(before, reapers.getAsLong(), "no model pool left behind");
        // jitllm: --parallel, and a missing TornadoVM SDK, are refused there too
        e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).hub(hub()).log(s -> {})
                .parallel(4).contextSize(2048).languageEngine(FornaxServer.LanguageEngine.JITLLM).build());
        assertTrue(e.getMessage().contains("jitllm"), e.getMessage());
        String sdk = System.getProperty("fornax.tornadovm.home");
        System.setProperty("fornax.tornadovm.home", dir.resolve("no-sdk").toString());
        try {
            var noSdk = assertThrows(IllegalStateException.class, () -> FornaxServer.builder().port(0).hub(hub()).log(s -> {})
                    .languageEngine(FornaxServer.LanguageEngine.JITLLM).build());
            assertTrue(noSdk.getMessage().contains("has no tornado-argfile"), noSdk.getMessage());
        } finally {
            if (sdk == null) System.clearProperty("fornax.tornadovm.home"); else System.setProperty("fornax.tornadovm.home", sdk);
        }
        assertEquals(before, reapers.getAsLong(), "no model pool left behind");
    }

    PooledEngines jitllm(boolean allowDownloads, String... models) {
        return new PooledEngines(hub(), new ModelPool(1L << 30, null), List.of(models), 0, 1, PullListener.NONE, s -> {},
                allowDownloads, FornaxServer.LanguageEngine.JITLLM);
    }

    @Test void jitllmRefusesWhatItCantRunBeforeLoadingAnything() {
        try (var e = jitllm(true)) {
            e.checkChat("qwen3-4b", false);
            ApiError vision = assertThrows(ApiError.class, () -> e.checkChat("qwen3-vl-4b", false));
            assertEquals(400, vision.status);
            assertTrue(vision.getMessage().contains("vision model"), vision.getMessage());
            ApiError images = assertThrows(ApiError.class, () -> e.checkChat("qwen3-4b", true));
            assertEquals(400, images.status);
            assertTrue(images.getMessage().contains("jitllm"), images.getMessage());
            assertEquals(1, e.slots(e.find("qwen3-4b", Capability.CHAT, false)));
        }
        try (var e = jitllm(false, "qwen3-vl-4b")) {   // offline: a download would fail differently
            ApiError startup = assertThrows(ApiError.class, e::warm);
            assertTrue(startup.getMessage().contains("vision model"), startup.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> new PooledEngines(hub(), new ModelPool(1L << 30, null), List.of(),
                2048, 4, PullListener.NONE, s -> {}, false, FornaxServer.LanguageEngine.JITLLM));
    }

    /** jitllm reserves an embedding model's whole context when it loads: llama.cpp's embedding default, not 8192. */
    @Test void aJitllmEmbeddingModelHasLlamaCppsEmbeddingContextAtMost() {
        assertEquals(2048, PooledEngines.jitllmEmbeddingContext(8192));
        assertEquals(2048, PooledEngines.jitllmEmbeddingContext(0));   // the model's own would reserve the most
        assertEquals(512, PooledEngines.jitllmEmbeddingContext(512));
    }

    /** Qwen-Image-Edit needs a picture, which /v1/images/generations doesn't take: refused, naming the image models that don't. */
    @Test void aModelThatNeedsAReferenceImageIsRefusedForGenerations() throws Exception {
        var set = ModelCatalog.require("qwen-image-edit");
        for (var p : set.parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[]{0});
        }
        try (var e = engines(false)) {
            ApiError x = assertThrows(ApiError.class, () -> e.images("qwen-image-edit", new Engines.ImageJob("p", 64, 64, 1, null, 0, 1)));
            assertEquals(400, x.status);
            String others = String.join(", ", ModelCatalog.of(org.liberationdata.fornax.hub.ModelSet.Kind.IMAGE).stream()
                    .filter(m -> !ModelCatalog.needsRefImage(m)).map(org.liberationdata.fornax.hub.ModelSet::id).toList());
            assertTrue(x.getMessage().startsWith("qwen-image-edit edits an image"), x.getMessage());
            assertTrue(x.getMessage().endsWith("; use " + others), x.getMessage());
            assertTrue(others.contains("flux2-klein") && !others.contains("qwen-image-edit"), others);
        }
    }

    /** A reference not in the cache has no facts, and listing it fetches nothing. */
    @Test void aReferenceNotInTheCacheHasNoFacts() {
        String ref = "someone/absent-embed-GGUF:Q4_K_M";
        try (var e = engines(false, ref)) {
            assertEquals(ModelFacts.NONE, factsOf(e, ref));
            assertFalse(Files.exists(dir.resolve("hf/models--someone--absent-embed-GGUF")));
        }
    }

    private ModelFacts factsOf(PooledEngines e, String id) {
        return e.models().stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow().facts();
    }

    private static byte[] header(int width) {
        return GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.tokens", new String[] {"a", "b"},
                "qwen3.embedding_length", width, "qwen3.context_length", 32768);
    }

    /** A model loaded for a request is listed loaded, after those it was started with, with its use's traits. */
    @Test void aLoadedModelIsListedLoadedAfterTheConfiguredOnes() {
        var pool = new ModelPool(1L << 30, null);
        AutoCloseable engine = () -> {};
        try (var e = new PooledEngines(hub(), pool, List.of("qwen3-0.6b"), 0, 1, PullListener.NONE, s -> {}, true)) {
            pool.acquire("CHAT:qwen3-vl-4b", 1, () -> engine).close();   // given back, it stays loaded
            pool.acquire("EMBEDDING:" + REF, 1, () -> engine).close();
            var listed = e.models();
            assertEquals(List.of("qwen3-0.6b", "qwen3-vl-4b", REF), listed.stream().map(Engines.Listed::id).limit(3).toList());
            assertEquals(List.of(false, true, true), listed.stream().map(Engines.Listed::loaded).limit(3).toList());
            assertEquals(List.of("chat", "vision"), listed.get(1).capabilities());
            assertEquals("embedding", listed.get(2).kind());
            assertEquals(List.of("embedding"), listed.get(2).capabilities());
        }
    }

    @Test void aModelOnDiskIsListedWithItsHeadersFactsUnloaded() throws Exception {
        Path models = Files.createDirectories(dir.resolve("models"));
        var chat = ModelCatalog.byName("qwen3-0.6b").orElseThrow();
        for (var p : chat.parts()) {
            Path f = models.resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, header(1024));
        }
        Path embed = Files.write(dir.resolve("my-embed.gguf"), header(512));
        try (var e = engines(false, embed.toString())) {
            assertEquals(new ModelFacts(null, 32768), factsOf(e, "qwen3-0.6b"));
            assertEquals(new ModelFacts(512, 32768), factsOf(e, embed.toString()));
            assertTrue(e.models().stream().noneMatch(Engines.Listed::loaded));
            Files.write(embed, GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.embedding_length", 256));
            assertEquals(new ModelFacts(256, null), factsOf(e, embed.toString()), "a replaced file is read again");
            Files.write(embed, java.util.Arrays.copyOf(header(512), 60));
            assertEquals(ModelFacts.NONE, factsOf(e, embed.toString()), "a damaged one says nothing");
        }
    }

    private void downloaded(String... ids) throws Exception {
        for (String id : ids) for (var p : ModelCatalog.require(id).parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, header(1024));
        }
    }

    /** Every served kind's, over HTTP; qwen-image-edit is an image model this API has no request for. */
    @Test void aModelsCapabilitiesAreWhatARequestCanAskOfIt() throws Exception {
        downloaded("qwen3-0.6b", "qwen3-vl-4b", "flux2-klein", "qwen-image-edit", "kokoro", "whisper-base.en");
        Files.write(dir.resolve("models/Qwen3-Embedding-0.6B-Q8_0.gguf"), header(1024));
        try (var server = FornaxServer.builder().port(0).hub(hub()).log(s -> {}).build().start();
             var http = java.net.http.HttpClient.newHttpClient()) {
            var r = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + server.port() + "/v1/models"))
                    .build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            var data = (List<?>) ((java.util.Map<?, ?>) org.liberationdata.fornax.Json.parse(r.body())).get("data");
            var byId = new java.util.HashMap<String, java.util.Map<?, ?>>();
            for (Object m : data) byId.put((String) ((java.util.Map<?, ?>) m).get("id"), (java.util.Map<?, ?>) m);
            assertEquals(List.of("chat"), byId.get("qwen3-0.6b").get("capabilities"));
            assertEquals(List.of("chat", "vision"), byId.get("qwen3-vl-4b").get("capabilities"));
            assertEquals(List.of("image"), byId.get("flux2-klein").get("capabilities"));
            assertEquals(List.of("speech"), byId.get("kokoro").get("capabilities"));
            assertEquals(List.of("transcription"), byId.get("whisper-base.en").get("capabilities"));
            var embed = byId.get(PooledEngines.EMBEDDING);
            assertEquals(List.of("embedding"), embed.get("capabilities"));
            assertEquals(1024, ((Number) embed.get("dimensions")).intValue());
            assertEquals(32768, ((Number) embed.get("context_length")).intValue());
            for (String id : List.of("flux2-klein", "kokoro", "whisper-base.en"))
                assertFalse(byId.get(id).containsKey("context_length"), id);
            assertEquals(List.of(), byId.get("qwen-image-edit").get("capabilities"));
        }
    }

    @Test void aVisionModelHasNoCapabilitiesWhereTheEngineDoesntRunIt() throws Exception {
        downloaded("qwen3-0.6b", "qwen3-vl-4b");
        try (var e = jitllm(false)) {
            var byId = e.models().stream().collect(java.util.stream.Collectors.toMap(Engines.Listed::id, Engines.Listed::capabilities));
            assertEquals(List.of("chat"), byId.get("qwen3-0.6b"));
            assertEquals(List.of(), byId.get("qwen3-vl-4b"));
        }
    }

    @Test void aModelOfAKindNoEndpointTakesHasNoCapabilities() {
        var song = ModelCatalog.all().stream().filter(m -> m.kind() == ModelSet.Kind.SONG).findFirst().orElseThrow();
        try (var e = engines(false, song.id())) {
            var listed = e.models().stream().filter(m -> m.id().equals(song.id())).findFirst().orElseThrow();
            assertEquals("song", listed.kind());
            assertEquals(List.of(), listed.capabilities());
            assertEquals(ModelFacts.NONE, listed.facts());
        }
    }

    /** A reference already in the cache has its file's facts before any request finds it; nothing is fetched for them. */
    @Test void aCachedReferenceHasItsFilesFacts() throws Exception {
        Path snapshot = Files.createDirectories(dir.resolve("hf/models--someone--some-embed-GGUF/snapshots/abc"));
        Path gguf = Files.write(snapshot.resolve("some-embed-Q4_K_M.gguf"), header(384));
        String ref = "someone/some-embed-GGUF:Q4_K_M";
        try (var e = engines(false, ref)) {
            assertEquals(new ModelFacts(384, 32768), factsOf(e, ref));
            e.find(ref, Capability.EMBEDDING, true);
            assertEquals(new ModelFacts(384, 32768), factsOf(e, ref));
            Files.delete(gguf);
            assertEquals(ModelFacts.NONE, factsOf(e, ref), "deleted while the server runs");
        }
    }

    /** What LocalModels throws, as the HTTP error a request gets: the one place the server maps them. */
    @Test void localModelsRefusalsAreTheirHttpErrors() {
        var unknown = (ApiError) PooledEngines.apiError(new UnknownModelException("no model x"));
        assertEquals(404, unknown.status);
        assertEquals("model_not_found", unknown.code);
        assertEquals("model", unknown.param);
        assertEquals("no model x", unknown.getMessage());
        var bad = (ApiError) PooledEngines.apiError(new IllegalArgumentException("x is a text-to-image model"));
        assertEquals(400, bad.status);
        assertEquals("model", bad.param);
        assertNull(bad.code);
        assertEquals("x is a text-to-image model", bad.getMessage());
        var io = (ApiError) PooledEngines.apiError(new java.io.UncheckedIOException("x: disk gone", new java.io.IOException("disk gone")));
        assertEquals(500, io.status);
        assertEquals("x: disk gone", io.getMessage());
        var state = (ApiError) PooledEngines.apiError(new IllegalStateException("x has no gguf among []"));
        assertEquals(500, state.status);
        assertEquals("x has no gguf among []", state.getMessage());
        var other = new UnsupportedOperationException("other");
        assertSame(other, PooledEngines.apiError(other));
    }

    /** A use the server has no engine for fails as the server's own fault, not the request's, once it gets that far. */
    @Test void aUseTheServerLoadsNothingForIsItsOwnFault() {
        try (var e = engines(true)) {
            var f = new LocalModels.Found("VISION:x", "x", Capability.VISION, java.util.Map.of(), null);
            var x = assertThrows(IllegalStateException.class, () -> e.lease(f));
            assertEquals("x: the server loads no model for VISION", x.getMessage());
        }
    }
}
