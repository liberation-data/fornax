package org.liberationdata.fornax.server;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.EngineFailure;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.ModelFailedException;
import org.liberationdata.fornax.ModelPool;
import org.liberationdata.fornax.ModelRefusedException;
import org.liberationdata.fornax.UnknownModelException;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.ImageMaker;
import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.Speech;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelFacts;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelReferences;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.jitllm.JitLlmModel;
import org.liberationdata.fornax.llama.ChatSlots;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.sd.DiffusionProvider;
import org.liberationdata.fornax.tts.TtsProvider;
import org.liberationdata.fornax.whisper.Transcript;
import org.liberationdata.fornax.whisper.WhisperProvider;
import org.liberationdata.fornax.whisper.internal.Transcripts;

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

/**
 * The server's engines, on the in-process providers a Java caller gets through fornax-api ({@code Fornax.open()}), so
 * each capability has one implementation: images, speech and transcription run on fornax-sd's, fornax-tts's and
 * fornax-whisper's providers, made here over one {@link LocalRuntime} with the server's settings. Chat and embeddings
 * still load llama.cpp or jitllm models here, on the same runtime, until they move to their providers too.
 *
 * <p>A model named by a request is found with the runtime's {@link LocalModels} (downloaded the first time, when
 * downloads are allowed; otherwise it must be one the server was started with, or a catalogue model already
 * downloaded), and kept loaded in its {@link ModelPool}, one for every model of every kind, which unloads the least
 * recently used to stay within its budget, and idle ones after its timeout. A model has one request at a time; others
 * wait for it. With {@code parallel} above 1, a language model is loaded with that many slots and has that many
 * requests at once ({@link #chatInSlot}), its KV cache counted in its size. What LocalModels and the providers refuse
 * becomes an HTTP error here, in one place ({@link #apiError}, {@link #provided}).
 *
 * <p>A name is a catalogue alias ({@code qwen3-4b}, {@code flux2-klein}, {@code kokoro}, {@code whisper-base.en}), an
 * {@code org/name[:TAG]} reference to one GGUF (or whisper.cpp) file, or a path to one. Embeddings take
 * {@link #EMBEDDING} by name, or a reference or path to an embedding GGUF.
 */
final class ProviderEngines implements Engines {
    /** The embedding model known by name. */
    static final String EMBEDDING = "qwen3-embedding-0.6b";
    private static final LlamaModel.Weights EMBEDDING_WEIGHTS = LlamaModel.Weights.QWEN3_EMBEDDING_0_6B;

    /**
     * The providers the server runs images, transcription and speech on, made from their factories rather than found
     * with {@link java.util.ServiceLoader}: the server depends on these engine modules, and a provider found on the
     * classpath besides would serve a route the server's own code doesn't.
     */
    static final List<LocalProvider.Factory> PROVIDERS =
            List.of(new WhisperProvider.Factory(), new DiffusionProvider.Factory(), new TtsProvider.Factory());

    private final LocalRuntime runtime;
    /** The providers' shared state, with {@link #runtime} put in it first: closed after them, which closes the runtime. */
    private final SharedState state;
    /** In the order made, closed first ({@link #close}): that stops the calls under way before the pool unloads. */
    private final List<LocalProvider> providers;
    private final LocalProvider imageProvider, speechProvider;
    private final Transcripts transcripts;
    private final FornaxHub hub;
    private final ModelPool pool;
    private final List<String> configured;
    private final int contextSize;
    /** A language model's slots ({@code parallel}) and their KV cache: fornax-llama's provider counts them alike. */
    private final ChatSlots chatSlots;
    /** Each listed model's facts, by use, GGUF, size and modification time: a file is read again only once it changes. */
    private final Map<String, ModelFacts> facts = new java.util.concurrent.ConcurrentHashMap<>();
    /** How the server's refusals read: its operator serves another model by restarting it with -m or --allow-downloads. */
    static final LocalModels.Wording WORDING = new LocalModels.Wording("this server",
            name -> "Start it with -m " + name + ", or with --allow-downloads to let requests name any model (downloaded on "
                    + "first use)",
            "GET /v1/models lists what is here");
    private final LocalModels models;
    private final boolean jitllm;   // language and embedding models run on jitllm, not llama.cpp

    /** Over a runtime made with these settings ({@link FornaxServer.Builder}'s), with the providers of {@link #PROVIDERS}. */
    ProviderEngines(LocalRuntime.Settings settings, FornaxServer.LanguageEngine languageEngine) {
        this(settings, languageEngine, PROVIDERS);
    }

    /**
     * Makes the runtime, puts it in a fresh state and makes the providers over it, so they find and keep models as the
     * routes here do. Registers the language models' leases with the runtime first, for {@link #warm}: llama.cpp and
     * jitllm models are loaded here, not by a provider, until chat and embeddings move to theirs.
     *
     * @param factories the providers' factories, among them one for each of images, speech and transcription (that one
     *                  a {@link Transcripts}): {@link #PROVIDERS}, or a test's
     * @throws IllegalArgumentException for parallel above 1 on jitllm, before the runtime (and its pool's reaper) is made,
     *                                  and as {@link LocalRuntime.Settings} refuses settings
     */
    @SuppressWarnings("this-escape")   // this::lease, which the runtime calls only from warm(), once this is made
    ProviderEngines(LocalRuntime.Settings settings, FornaxServer.LanguageEngine languageEngine,
                    List<LocalProvider.Factory> factories) {
        this.jitllm = languageEngine == FornaxServer.LanguageEngine.JITLLM;
        if (jitllm && settings.parallel() > 1)
            throw new IllegalArgumentException("parallel is for llama.cpp; jitllm answers one request at a time per model");
        this.chatSlots = new ChatSlots(settings.contextSize(), settings.parallel());
        this.hub = settings.hub();
        this.configured = settings.models();
        this.contextSize = settings.contextSize();
        this.runtime = new LocalRuntime(settings);
        this.pool = runtime.pool();
        this.models = runtime.models();
        this.state = new SharedState();
        List<LocalProvider> made = new ArrayList<>();
        try {
            state.put(LocalRuntime.class, runtime);
            runtime.leases(Capability.CHAT, this::lease);
            runtime.leases(Capability.EMBEDDING, this::lease);
            for (LocalProvider.Factory f : factories) made.add(f.create(FornaxConfig.local(), state));
            this.providers = List.copyOf(made);
            this.imageProvider = provider(Capability.IMAGE);
            this.speechProvider = provider(Capability.SPEECH);
            if (!(provider(Capability.TRANSCRIPTION) instanceof Transcripts t))
                throw new IllegalStateException("the transcription provider gives no whole transcripts (Transcripts)");
            this.transcripts = t;
        } catch (RuntimeException e) {   // nobody else could close what was made: the runtime's pool has a reaper thread
            closeAll(made, e);
            throw e;
        }
    }

    /** The first provider made for this capability. */
    private LocalProvider provider(Capability c) {
        return providers.stream().filter(p -> p.capabilities().contains(c)).findFirst()
                .orElseThrow(() -> new IllegalStateException("no provider here runs " + c));
    }

    /** The runtime its providers and its own language models share: one pool, one budget, one {@link LocalModels}. */
    LocalRuntime runtime() { return runtime; }

    /**
     * Loads (downloading first if need be) each model the server was started with, for what {@link LocalModels#use}
     * says it is: {@link LocalRuntime#warm}, which logs each "loaded ... in ...s". A chat model this server's language
     * engine can't run (a vision model on jitllm) fails first, before anything is downloaded. What the lookup refuses
     * fails as the HTTP error a request would get ({@link #apiError}), which {@link FornaxServer#start} reports by its
     * message.
     */
    void warm() {
        for (String name : configured)
            if (models.use(name) == Capability.CHAT) check(find(name, Capability.CHAT, false), false);
        try { runtime.warm(); }
        catch (IllegalArgumentException | UncheckedIOException e) { throw apiError(e); }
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
    static String withoutCode(IllegalStateException e) { return EngineFailure.withoutCode(e); }

    /**
     * A failure the request caused (rc 2: the prompt is longer than the context; 6: a bad schema; 7: bad input) as a
     * 400; a prompt too long has OpenAI's {@code context_length_exceeded} code, which clients check to trim a conversation.
     */
    static RuntimeException engineError(IllegalStateException e) {
        if (!EngineFailure.byRequest(e)) return e;
        String msg = EngineFailure.withoutCode(e);
        return EngineFailure.code(e).getAsInt() == EngineFailure.CONTEXT_EXCEEDED
                ? new ApiError(400, "invalid_request_error", msg, "messages", "context_length_exceeded")
                : ApiError.badRequest(msg, null);
    }

    // ---- embeddings ----

    @Override public LlamaModel.Embeddings embed(String model, List<String> texts) {
        Found f = find(model, Capability.EMBEDDING, true);
        try (ModelPool.Lease<AutoCloseable> lease = lease(f)) {
            if (lease.model() instanceof JitLlmModel j) {
                // only a text longer than the context is the request's fault; running out of GPU memory isn't
                try { return j.embeddings(texts); }
                catch (IllegalStateException e) {
                    if (EngineFailure.code(e).isPresent()) throw ApiError.badRequest(withoutCode(e), "input");
                    throw e;
                }
            }
            try { return ((LlamaModel) lease.model()).embeddings(texts, LlamaModel.EmbedOptions.DEFAULT); }
            catch (ModelFailedException e) { throw e; }
            catch (IllegalStateException e) { throw ApiError.badRequest(e.getMessage(), "input"); }   // a text longer than the context
        }
    }

    // ---- images ----

    /**
     * fornax-sd's {@link ImageMaker}, with the job's seed (the route picks one when the request names none). A set that
     * edits an image is refused first, as the maker would refuse it without saying what to use instead; a prompt that
     * names a file is refused by the maker before the set loads, a 400 on {@code prompt}.
     */
    @Override public List<Image> images(String model, ImageJob job) {
        Found f = find(model, Capability.IMAGE, true);
        if (ModelCatalog.needsRefImage(f.set()))
            throw ApiError.badRequest(f.set().id() + " edits an image, which /v1/images/generations doesn't take; use "
                    + String.join(", ", ModelCatalog.of(Kind.IMAGE).stream().filter(m -> !ModelCatalog.needsRefImage(m))
                            .map(ModelSet::id).toList()), "model");
        var request = new ImageRequest(job.prompt(), job.width(), job.height(), job.n(), job.steps(), job.cfg(), job.seed());
        try { return opened(imageProvider, f.id(), ImageMaker.class).generate(request); }
        catch (RuntimeException e) { throw provided(e, "prompt"); }
    }

    // ---- speech ----

    /**
     * fornax-tts's {@link Speaker}: its speech is the engine's audio on the 16-bit grid of the WAV the route sends
     * ({@link org.liberationdata.fornax.api.internal.Wav#stereo16}), and a voice the model hasn't is a 400.
     */
    @Override public Speech speak(String model, String text, String voice, float speed) {
        checkField("voice", () -> Requests.voice(voice));   // before anything is looked up, downloaded or loaded
        Found f = find(model, Capability.SPEECH, true);
        try { return opened(speechProvider, f.id(), Speaker.class).speak(text, voice, speed); }
        catch (RuntimeException e) { throw provided(e, "voice"); }
    }

    /** What {@code check} gives, its refusal ({@link Requests}' IllegalArgumentException) a 400 for this field. */
    static <T> T checkedField(String param, java.util.function.Supplier<T> check) {
        try { return check.get(); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(e.getMessage(), param); }
    }

    /** {@link #checkedField} for a check that gives nothing back. */
    static void checkField(String param, Runnable check) {
        checkedField(param, () -> { check.run(); return null; });
    }

    // ---- transcription ----

    /**
     * fornax-whisper's provider, through {@link Transcripts} for the whole transcript; whisper's own refusals (a
     * language, audio that is no sound) are thrown as they are, for the route to place.
     */
    @Override public Transcript transcribe(String model, Audio audio, String language, String prompt) {
        Found f = find(model, Capability.TRANSCRIPTION, true);
        try { return transcripts.transcript(f.id(), audio, language, prompt); }
        catch (RuntimeException e) { throw provided(e, null); }
    }

    /**
     * The provider's model by the id {@link #find} gave it for the provider's use (a catalogue alias as its id, a
     * reference or path as given), so the provider finds the same model, under the same key, in the same
     * {@link LocalModels}.
     */
    private static <T extends Model> T opened(LocalProvider provider, String model, Class<T> as) {
        Model m = provider.open(model);
        if (m == null) throw new IllegalStateException(model + ": the server has no " + as.getSimpleName() + " for it");
        return as.cast(m);
    }

    /**
     * What a provider's call threw, as the HTTP error the server gave when it ran the engines itself: the lookup's
     * refusals as {@link #apiError} gives them (a name of the wrong kind, now a {@link ModelRefusedException}, still a
     * 400 on {@code model}); a model that failed as the engine's own exception, which the provider wraps in fornax-api's
     * with the same message, so that the server's log keeps the detail; and a plain IllegalArgumentException, the
     * request's fault, a 400 on {@code param} (null: as it is, for the route to place). Anything else as it is.
     */
    static RuntimeException provided(RuntimeException e, String param) {
        if (e instanceof UnknownModelException || e instanceof ModelRefusedException || e instanceof UncheckedIOException)
            return apiError(e);
        if (e instanceof org.liberationdata.fornax.api.ModelFailedException told
                && told.getCause() instanceof ModelFailedException engine) return engine;
        if (param != null && e instanceof IllegalArgumentException) return ApiError.badRequest(e.getMessage(), param);
        return e;
    }

    // ---- models ----

    /**
     * The models it was started with, then what is here ({@link LocalModels#here}): those loaded, the catalogue's
     * downloaded models and {@link #EMBEDDING} if it is downloaded, as fornax-api's in-process providers list theirs.
     */
    @Override public List<Listed> models() {
        Map<String, Listed> out = new LinkedHashMap<>();
        Set<String> loaded = new java.util.HashSet<>();
        for (var e : pool.entries()) if (e.loaded()) loaded.add(e.key());
        for (String name : configured) {
            Capability use = models.use(name);
            String id = models.canonical(name, use);
            out.putIfAbsent(id, listed(id, use, loaded.contains(LocalModels.key(use, id))));
        }
        for (LocalModels.Here h : models.here(LocalModels.USES)) out.putIfAbsent(h.id(), listed(h.id(), h.use(), h.loaded()));
        return List.copyOf(out.values());
    }

    private Listed listed(String id, Capability use, boolean loaded) {
        return new Listed(id, kind(id, use), loaded, facts(id, use), capabilities(id, use));
    }

    /**
     * What a request can ask of the model here: its traits ({@link LocalModels#traits}), as fornax-api's in-process
     * providers give them (none for an image set that edits, which images() refuses), but nothing of a vision model
     * when jitllm, which check() refuses it for, runs the language models.
     */
    private List<String> capabilities(String id, Capability use) {
        ModelSet set = use == Capability.EMBEDDING ? null : ModelCatalog.byName(id).orElse(null);
        Set<Capability> traits = LocalModels.traits(use, set);
        if (traits.contains(Capability.VISION) && jitllm) return List.of();   // as check() refuses
        return traits.stream().map(c -> c.name().toLowerCase(Locale.ROOT)).toList();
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

    /**
     * Closes the providers, which stops the image or transcription each is running (speech, which the engine decodes
     * in one go, finishes first), and then the state, which closes the runtime: its pool unloads every model.
     */
    @Override public void close() { closeAll(providers, null); }

    /** {@link #close} for what has been made so far; failures are thrown, or added to {@code failing}'s when it fails already. */
    private void closeAll(List<LocalProvider> made, RuntimeException failing) {
        RuntimeException first = failing;
        for (LocalProvider p : made) {
            try { p.close(); }
            catch (RuntimeException e) { if (first == null) first = e; else first.addSuppressed(e); }
        }
        try { state.close(); }
        catch (RuntimeException e) { if (first == null) first = e; else first.addSuppressed(e); }
        if (failing == null && first != null) throw first;
    }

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
        long kv = chatSlots.kvBytes(f, slots);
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

    /**
     * A language model's slots ({@link ChatSlots#slots}): {@code parallel}, except for a vision model, whose images a
     * model with slots can't take, and on jitllm, which has none.
     */
    int slots(Found f) { return jitllm ? 1 : chatSlots.slots(f); }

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
}
