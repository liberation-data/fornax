package org.liberationdata.fornax.server;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.ModelFailedException;
import org.liberationdata.fornax.ModelPool;
import org.liberationdata.fornax.UnknownModelException;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelFacts;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelReferences;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.hub.PullListener;
import org.liberationdata.fornax.jitllm.JitLlmModel;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.sd.DiffusionModel;
import org.liberationdata.fornax.tts.TtsModel;
import org.liberationdata.fornax.whisper.Transcript;
import org.liberationdata.fornax.whisper.WhisperModel;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The server's engines: a model named by a request is found with {@link LocalModels} (downloaded the first time, when
 * downloads are allowed; otherwise it must be one the server was started with, or a catalogue model already
 * downloaded), and kept loaded in a {@link ModelPool}, which unloads the least recently used to stay within its budget, and idle
 * ones after its timeout. A model has one request at a time; others wait for it. With {@code parallel} above 1, a language
 * model is loaded with that many slots and has that many requests at once ({@link #chatInSlot}), its KV cache counted
 * in its size. What LocalModels refuses becomes an HTTP error here, in one place ({@link #apiError}).
 *
 * <p>A name is a catalogue alias ({@code qwen3-4b}, {@code flux2-klein}, {@code kokoro}, {@code whisper-base.en}), an
 * {@code org/name[:TAG]} reference to one GGUF (or whisper.cpp) file, or a path to one. Embeddings take
 * {@link #EMBEDDING} by name, or a reference or path to an embedding GGUF.
 */
final class PooledEngines implements Engines {
    /** The embedding model known by name. */
    static final String EMBEDDING = "qwen3-embedding-0.6b";
    private static final LlamaModel.Weights EMBEDDING_WEIGHTS = LlamaModel.Weights.QWEN3_EMBEDDING_0_6B;
    /** OpenAI's voice names, which clients send by default: each gets the model's own default voice. */
    static final Set<String> OPENAI_VOICES = Set.of("alloy", "ash", "ballad", "coral", "echo", "fable", "nova", "onyx",
            "sage", "shimmer", "verse", "marin", "cedar");
    private static final Pattern RC = Pattern.compile("\\(rc=(\\d+)\\)");

    private final FornaxHub hub;
    private final ModelPool pool;
    private final List<String> configured;
    private final int contextSize;
    private final int parallel;   // chat requests at once per language model: its slots
    /** Each model with slots' KV cache, by GGUF: read from its header once, not on every request. */
    private final Map<String, Long> kvBytes = new java.util.concurrent.ConcurrentHashMap<>();
    /** Each listed model's facts, by use, GGUF, size and modification time: a file is read again only once it changes. */
    private final Map<String, ModelFacts> facts = new java.util.concurrent.ConcurrentHashMap<>();
    private final Consumer<String> log;
    /** How the server's refusals read: its operator serves another model by restarting it with -m or --allow-downloads. */
    static final LocalModels.Wording WORDING = new LocalModels.Wording("this server",
            name -> "Start it with -m " + name + ", or with --allow-downloads to let requests name any model (downloaded on "
                    + "first use)",
            "GET /v1/models lists what is here");
    private final LocalModels models;
    private final boolean jitllm;   // language and embedding models run on jitllm, not llama.cpp

    /** allowDownloads: whether a request may name a model the server wasn't started with that isn't downloaded. */
    PooledEngines(FornaxHub hub, ModelPool pool, List<String> configured, int contextSize, int parallel, PullListener pulls,
                  Consumer<String> log, boolean allowDownloads) {
        this(hub, pool, configured, contextSize, parallel, pulls, log, allowDownloads, FornaxServer.LanguageEngine.LLAMA_CPP);
    }

    PooledEngines(FornaxHub hub, ModelPool pool, List<String> configured, int contextSize, int parallel, PullListener pulls,
                  Consumer<String> log, boolean allowDownloads, FornaxServer.LanguageEngine languageEngine) {
        this.jitllm = languageEngine == FornaxServer.LanguageEngine.JITLLM;
        if (jitllm && parallel > 1)
            throw new IllegalArgumentException("parallel is for llama.cpp; jitllm answers one request at a time per model");
        if (parallel > 1 && contextSize <= 0)
            throw new IllegalArgumentException("parallel needs each slot's context size: set contextSize (not 0)");
        this.parallel = parallel;
        this.hub = hub;
        this.pool = pool;
        this.configured = List.copyOf(configured);
        this.contextSize = contextSize;
        this.log = log;
        this.models = new LocalModels(hub, pool, configured, allowDownloads,
                Map.of(EMBEDDING, EMBEDDING_WEIGHTS.repo + ":" + EMBEDDING_WEIGHTS.modelFile), pulls, log, WORDING);
    }

    /** Loads (downloading first if need be) each model the server was started with, for what {@link LocalModels#use} says it is. */
    void warm() {
        for (String name : configured) {
            Capability use = models.use(name);
            // a model this server's engine can't run fails now, before it is downloaded, not on every request
            if (use == Capability.CHAT) check(find(name, use, false), false);
            Found f = find(name, use, true);
            // a reference downloaded just now has a header to read, which may say otherwise; read from the file found,
            // as the cache alone can't say which file a branch or tag (@main) names
            Path gguf = f.set() == null ? f.files().get("gguf") : null;
            if (gguf != null) {
                Capability now = models.reread(name, gguf);
                if (now != use) f = find(name, use = now, true);
            }
            long t0 = System.nanoTime();
            lease(f).close();   // loaded, and left in the pool
            log.accept(String.format(Locale.ROOT, "loaded %s in %.1fs", f.id(), (System.nanoTime() - t0) / 1e9));
        }
    }

    /** What a model is for: {@link LocalModels#use(String)}. */
    Capability use(String name) { return models.use(name); }

    // ---- chat ----

    @Override public void checkChat(String model, boolean images) { check(find(model, Capability.CHAT, false), images); }

    private void check(Found f, boolean images) {
        if (jitllm && f.set() != null && f.set().kind() == Kind.VISION)
            throw ApiError.badRequest(f.id() + " is a vision model, which this server's language engine (jitllm) doesn't run", "model");
        if (jitllm && images)
            throw ApiError.badRequest("this server's language engine (jitllm) takes no images", "messages");
        if (images && (f.set() == null || f.set().kind() != Kind.VISION))
            throw ApiError.badRequest(f.id() + " takes no images; use a vision model (" + LocalModels.ids(Kind.VISION) + ")", "messages");
    }

    @Override public String chat(String model, String requestJson, boolean images, Consumer<String> onContent, Stopper stop) {
        Found f = find(model, Capability.CHAT, true);
        check(f, images);
        try (ModelPool.Lease<AutoCloseable> lease = lease(f)) {
            if (lease.model() instanceof JitLlmModel j) {
                stop.attach(j::cancel);
                try { return j.chatJson(requestJson, onContent); }
                catch (IllegalStateException e) { throw engineError(e); }
                finally { stop.detach(); }
            }
            LlamaModel m = (LlamaModel) lease.model();
            if (m.slots() > 1) return chatInSlot(sub -> m.chatJsonAsync(requestJson, List.of(), sub), onContent, stop);
            stop.attach(m::cancel);
            try { return m.chatJson(requestJson, onContent); }
            catch (IllegalStateException e) { throw engineError(e); }
            finally { stop.detach(); }
        }
    }

    /**
     * A chat on a model with slots, where cancel() would stop every slot's request. This one is stopped through its
     * subscription instead (a stop sequence, a client that has gone): the engine then ends just this request with the
     * text so far, as {@code cancel()} ends a serial chat, so the callers see what they would there. The content
     * pieces arrive through a buffer on another thread, so this returns only once the last of them has been
     * delivered: the stream's final chunk must not overtake its content.
     * @param start runs the chat, streaming its content to the subscriber ({@code LlamaModel.chatJsonAsync})
     */
    static String chatInSlot(Function<Flow.Subscriber<String>, CompletableFuture<String>> start, Consumer<String> onContent,
                             Stopper stop) {
        CompletableFuture<Flow.Subscription> subscribed = new CompletableFuture<>();
        CompletableFuture<Void> delivered = new CompletableFuture<>();   // no more pieces will reach onContent
        // attached first, so a stop asked for already cancels the subscription in onSubscribe, before any piece
        stop.attach(() -> subscribed.thenAccept(s -> { s.cancel(); delivered.complete(null); }));
        try {
            var f = start.apply(new Flow.Subscriber<String>() {
                @Override public void onSubscribe(Flow.Subscription s) {
                    subscribed.complete(s);
                    s.request(Long.MAX_VALUE);
                }
                @Override public void onNext(String piece) {
                    if (onContent == null) return;
                    try { onContent.accept(piece); }
                    catch (RuntimeException | Error e) { delivered.complete(null); throw e; }   // cancels the subscription
                }
                @Override public void onError(Throwable t) { delivered.complete(null); }
                @Override public void onComplete() { delivered.complete(null); }
            });
            String reply = f.join();
            delivered.join();
            return reply;
        } catch (CompletionException e) {
            if (e.getCause() instanceof IllegalStateException ise) throw engineError(ise);
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw e;
        } finally { stop.detach(); }
    }

    /** An engine's message without its "engine (rc=N): " prefix. */
    static String withoutCode(IllegalStateException e) {
        String m = String.valueOf(e.getMessage());
        int at = m.indexOf("): ");
        return at < 0 ? m : m.substring(at + 3);
    }

    /**
     * A failure the request caused (rc 2: the prompt is longer than the context; 6: a bad schema; 7: bad input) as a
     * 400; a prompt too long has OpenAI's {@code context_length_exceeded} code, which clients check to trim a conversation.
     */
    static RuntimeException engineError(IllegalStateException e) {
        Matcher m = RC.matcher(String.valueOf(e.getMessage()));
        if (m.find() && Set.of("2", "6", "7").contains(m.group(1))) {
            String msg = e.getMessage().substring(e.getMessage().indexOf("): ") + 3);
            return m.group(1).equals("2") ? new ApiError(400, "invalid_request_error", msg, "messages", "context_length_exceeded")
                    : ApiError.badRequest(msg, null);
        }
        return e;
    }

    // ---- embeddings ----

    @Override public LlamaModel.Embeddings embed(String model, List<String> texts) {
        Found f = find(model, Capability.EMBEDDING, true);
        try (ModelPool.Lease<AutoCloseable> lease = lease(f)) {
            if (lease.model() instanceof JitLlmModel j) {
                // only a text longer than the context is the request's fault; running out of GPU memory isn't
                try { return j.embeddings(texts); }
                catch (IllegalStateException e) {
                    if (RC.matcher(String.valueOf(e.getMessage())).find()) throw ApiError.badRequest(withoutCode(e), "input");
                    throw e;
                }
            }
            try { return ((LlamaModel) lease.model()).embeddings(texts, LlamaModel.EmbedOptions.DEFAULT); }
            catch (ModelFailedException e) { throw e; }
            catch (IllegalStateException e) { throw ApiError.badRequest(e.getMessage(), "input"); }   // a text longer than the context
        }
    }

    // ---- images ----

    @Override public List<BufferedImage> images(String model, ImageJob job) {
        Found f = find(model, Capability.IMAGE, true);
        if (ModelCatalog.needsRefImage(f.set()))
            throw ApiError.badRequest(f.set().id() + " edits an image, which /v1/images/generations doesn't take; use "
                    + String.join(", ", ModelCatalog.of(Kind.IMAGE).stream().filter(m -> !ModelCatalog.needsRefImage(m)).map(ModelSet::id).toList()), "model");
        double cfg = job.cfg() != null ? job.cfg() : ModelCatalog.imageCfg(f.set());
        int steps = job.steps() != null ? job.steps() : ModelCatalog.imageSteps(f.set());
        List<DiffusionModel.Request> requests = new ArrayList<>();
        try {   // before anything is loaded
            for (int i = 0; i < job.n(); i++)
                requests.add(new DiffusionModel.Request(job.prompt(), job.width(), job.height(), steps, cfg, job.seed() + i));
        } catch (IllegalArgumentException e) { throw ApiError.badRequest(e.getMessage(), "prompt"); }
        try (ModelPool.Lease<DiffusionModel> lease = lease(f)) {
            List<BufferedImage> out = new ArrayList<>();
            for (var r : requests) out.addAll(lease.model().generate(r));
            return out;
        }
    }

    // ---- speech ----

    @Override public Audio speak(String model, String text, String voice, float speed) {
        noFile(voice);   // before anything is looked up, downloaded or loaded
        Found f = find(model, Capability.SPEECH, true);
        try (ModelPool.Lease<TtsModel> lease = lease(f)) {
            TtsModel tts = lease.model();
            String v = voice(f.id(), tts.voices(), voice);
            TtsModel.Options o = speed > 0 ? TtsModel.Options.DEFAULT.withSpeed(speed) : TtsModel.Options.DEFAULT;
            return tts.speak(text, v, o, null);
        }
    }

    /**
     * The voice to pass to the engine: the model's own by that name, its first for none or one of OpenAI's, null if it
     * has none. Nothing else gets through, as fornax-tts reads "@file" as a clip on this machine to speak like.
     */
    static String voice(String model, List<String> voices, String voice) {
        boolean byDefault = voice == null || OPENAI_VOICES.contains(voice.toLowerCase(Locale.ROOT)) && !voices.contains(voice);
        if (voices.isEmpty()) {
            if (!byDefault) throw ApiError.badRequest(model + " has no voices: leave voice out", "voice");
            return null;
        }
        String v = byDefault ? voices.get(0) : voice;
        if (!voices.contains(v))
            throw ApiError.badRequest(model + " has no voice " + v + "; its voices: " + String.join(", ", voices), "voice");
        noFile(v);
        return v;
    }

    private static void noFile(String voice) {
        if (voice != null && voice.startsWith("@")) throw ApiError.badRequest("voice must be the name of a voice, not a file", "voice");
    }

    // ---- transcription ----

    @Override public Transcript transcribe(String model, Audio audio, String language, String prompt) {
        Found f = find(model, Capability.TRANSCRIPTION, true);
        var o = WhisperModel.Options.DEFAULT.withLanguage(language);
        if (prompt != null) o = o.withInitialPrompt(prompt);
        try (ModelPool.Lease<WhisperModel> lease = lease(f)) {
            return lease.model().transcribe(audio, o);
        }
    }

    // ---- models ----

    @Override public List<Listed> models() {
        Map<String, Listed> out = new LinkedHashMap<>();
        Set<String> loaded = new java.util.HashSet<>();
        for (var e : pool.entries()) if (e.loaded()) loaded.add(e.key());
        for (String name : configured) {
            Capability use = models.use(name);
            String id = models.canonical(name, use);
            out.putIfAbsent(id, listed(id, use, loaded.contains(LocalModels.key(use, id))));
        }
        for (String key : loaded) {
            int colon = key.indexOf(':');
            String id = key.substring(colon + 1);
            out.putIfAbsent(id, listed(id, Capability.valueOf(key.substring(0, colon)), true));
        }
        for (ModelSet m : ModelCatalog.all()) {
            if (!ModelCatalog.hasServerEndpoint(m.kind()) || !LocalModels.served(m) || out.containsKey(m.id())) continue;
            if (hub.status(m).available()) out.put(m.id(), listed(m.id(), models.use(m.id()), false));
        }
        if (!out.containsKey(EMBEDDING) && hub.find(EMBEDDING_WEIGHTS.repo, EMBEDDING_WEIGHTS.modelFile).isPresent())
            out.put(EMBEDDING, listed(EMBEDDING, Capability.EMBEDDING, false));
        return List.copyOf(out.values());
    }

    private Listed listed(String id, Capability use, boolean loaded) {
        String kind = kind(id, use);
        return new Listed(id, kind, loaded, facts(id, use), capabilities(id, kind));
    }

    /** What a request can ask of the model here: nothing of one that every request is refused for. */
    private List<String> capabilities(String id, String kind) {
        return switch (kind) {
            case "vision" -> jitllm ? List.of() : List.of("chat", "vision");   // as check() refuses
            case "image" -> ModelCatalog.byName(id).filter(ModelCatalog::needsRefImage).isPresent() ? List.of() : List.of("image");   // as images() refuses
            case "chat", "embedding", "speech", "transcription" -> List.of(kind);
            default -> List.of();
        };
    }

    /** A language or embedding model's facts, from its GGUF if it is here (nothing is fetched). Each file is read once. */
    private ModelFacts facts(String id, Capability use) {
        if (use != Capability.CHAT && use != Capability.EMBEDDING) return ModelFacts.NONE;
        return gguf(id, use).map(p -> facts.computeIfAbsent(use + ":" + p + ":" + stamp(p), k -> ModelFacts.of(p, use == Capability.EMBEDDING)))
                .orElse(ModelFacts.NONE);
    }

    /** Changes when the file does, so a file replaced while the server runs is read again. */
    private static String stamp(Path p) {
        try { return java.nio.file.Files.size(p) + ":" + java.nio.file.Files.getLastModifiedTime(p).toMillis(); }
        catch (IOException e) { return ""; }
    }

    /** The model's GGUF, if it is on disk: a path, a model found for a request, or a cached catalogue or Hub file. */
    private Optional<Path> gguf(String id, Capability use) {
        if (ModelReferences.isPath(id)) return models.onDisk(id);
        Found f = models.found(use, id).orElse(null);
        if (f != null && f.files().containsKey("gguf")) return Optional.of(f.file("gguf"));
        if (use == Capability.EMBEDDING && id.equals(EMBEDDING)) return hub.find(EMBEDDING_WEIGHTS.repo, EMBEDDING_WEIGHTS.modelFile);
        var set = ModelCatalog.byName(id);
        if (set.isPresent()) return set.get().parts().stream().filter(p -> p.role().equals("gguf")).findFirst().flatMap(hub::find);
        return models.onDisk(id);
    }

    /** The first model the server was started with for that use, else Fornax's usual one (none for chat or images). */
    @Override public String defaultModel(Capability use) {
        return configured.stream().filter(n -> models.use(n) == use).findFirst().orElse(switch (use) {
            case EMBEDDING -> EMBEDDING;
            case SPEECH -> "kokoro";
            case TRANSCRIPTION -> "whisper-base.en";
            default -> null;
        });
    }

    private static String kind(String name, Capability use) {
        if (use == Capability.EMBEDDING) return "embedding";
        var set = ModelCatalog.byName(name);
        return set.map(s -> s.kind().name().toLowerCase(Locale.ROOT)).orElse(use.name().toLowerCase(Locale.ROOT));
    }

    @Override public void close() { pool.close(); }

    // ---- finding and loading ----

    /**
     * The model a request names, for use ({@link LocalModels#find}), its refusals as the HTTP errors they are: a name
     * that names nothing here a 404, a request about a model that is there a 400, the Hub or the disk failing a 500.
     */
    Found find(String model, Capability use, boolean fetch) {
        try { return models.find(model, use, fetch); }
        catch (RuntimeException e) { throw apiError(e); }
    }

    /** The model, from the pool, loaded now unless it already is: its KV cache counted in its size when it has slots. */
    @SuppressWarnings("unchecked")
    <M extends AutoCloseable> ModelPool.Lease<M> lease(Found f) {
        int slots = slots(f);
        long kv = slots > 1
                ? kvBytes.computeIfAbsent(f.file("gguf").toString(), g -> LlamaModel.kvCacheBytes(g, contextSize * slots)) : 0;
        try { return (ModelPool.Lease<M>) (ModelPool.Lease<?>) models.lease(f, kv, slots, this::load); }
        catch (UncheckedIOException e) { throw apiError(e); }   // an engine's other failures, and load's ApiErrors, as they are
    }

    /** What {@link LocalModels} throws, as the server's error: the one place its exceptions become HTTP statuses. */
    static RuntimeException apiError(RuntimeException e) {
        if (e instanceof UnknownModelException) return ApiError.noSuchModel(e.getMessage());
        if (e instanceof IllegalArgumentException) return ApiError.badRequest(e.getMessage(), "model");
        if (e instanceof UncheckedIOException || e instanceof IllegalStateException) return ApiError.server(e);
        return e;
    }

    /** A language model's slots: {@link #parallel}, except for a vision model, whose images a model with slots can't take. */
    int slots(Found f) {
        if (jitllm) return 1;
        return f.use() == Capability.CHAT && !(f.set() != null && f.set().kind() == Kind.VISION) ? parallel : 1;
    }

    private AutoCloseable load(Found f) {
        if (jitllm && (f.use() == Capability.CHAT || f.use() == Capability.EMBEDDING)) {
            try {
                return f.use() == Capability.EMBEDDING
                        ? new JitLlmModel(f.file("gguf").toString(), jitllmEmbeddingContext(contextSize),
                                JitLlmModel.Mode.EMBED)
                        : new JitLlmModel(f.file("gguf").toString(), contextSize, JitLlmModel.Mode.CHAT);
            } catch (IllegalStateException e) {
                // a file jitllm has no model for (a vision GGUF named by path or reference): the request's to fix
                if (String.valueOf(e.getMessage()).contains("(rc=7)")) throw ApiError.badRequest(f.id() + ": " + withoutCode(e), "model");
                throw e;
            }
        }
        int slots = slots(f);
        if (slots > 1) return new LlamaModel(f.file("gguf").toString(), -1, contextSize, slots);
        return switch (f.use()) {
            case CHAT -> new LlamaModel(f.file("gguf").toString(),
                    f.set() != null && f.set().kind() == Kind.VISION ? f.file("mmproj").toString() : null, -1, contextSize);
            case EMBEDDING -> new LlamaModel(f.file("gguf").toString(), -1, contextSize, LlamaModel.Mode.EMBED);
            case IMAGE -> new DiffusionModel(DiffusionModel.Config.builder().diffusionModel(f.file("diffusion_model").toString())
                    .vae(f.file("vae").toString()).llm(f.file("llm").toString()).build());
            case SPEECH -> new TtsModel(f.file("gguf").toString(), f.file("mmproj").toString());
            case TRANSCRIPTION -> new WhisperModel(f.file("model").toString(), alignment(f.file("model")), true);
            default -> throw new IllegalStateException(f.id() + ": the server loads no model for " + f.use());
        };
    }

    /**
     * The context a jitllm embedding model is loaded with: llama.cpp's embedding default (2048 tokens), or contextSize
     * if that is smaller. llama.cpp's embedding context starts at 512 tokens and grows up to contextSize when a text
     * needs it; jitllm reserves the KV cache for the whole context when the model loads, and can't grow it without
     * reloading the model, so a fixed context the size of llama.cpp's default stands in for that. 0 (the model's
     * own, 32768 tokens for Qwen3-Embedding) would reserve the most, so it gets the default too.
     */
    static int jitllmEmbeddingContext(int contextSize) {
        int d = LlamaModel.defaultContext(LlamaModel.Mode.EMBED);
        return contextSize > 0 ? Math.min(contextSize, d) : d;
    }

    /** The DTW alignment heads for one of whisper.cpp's own files, else none (as fornax transcribe does). */
    private static WhisperModel.Alignment alignment(Path model) {
        String name = model.getFileName().toString();
        for (WhisperModel.Weights w : WhisperModel.Weights.values()) if (w.file.equals(name)) return w.alignment;
        return WhisperModel.Alignment.NONE;
    }
}
