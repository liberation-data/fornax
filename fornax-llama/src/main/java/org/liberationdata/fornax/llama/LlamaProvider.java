package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.EngineFailure;
import org.liberationdata.fornax.ModelFailedException;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.Embedder;
import org.liberationdata.fornax.api.Embeddings;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Reply;
import org.liberationdata.fornax.api.internal.Json;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelSet.Kind;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * fornax-api's chat and embeddings in-process, through llama.cpp: with fornax-llama on the classpath,
 * {@code Fornax.open()} runs a chat or vision model (a catalogue alias, an {@code org/name:TAG} reference or a GGUF's
 * path) as a {@link Chat}, and an embedding model ({@code qwen3-embedding-0.6b}, or an embedding GGUF by reference or
 * path) as an {@link Embedder}. Models load as Fornax4j Server loads them, with its default context, so a call
 * answers and fails alike in-process and on a server ({@link InProcessProvider} has the rest: names, downloads, the
 * pool, closing).
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}; use it through {@code Fornax}.
 */
public final class LlamaProvider extends InProcessProvider {

    /** The embedding model known by name: the one Fornax4j Server serves by that name. */
    static final String EMBEDDING = "qwen3-embedding-0.6b";
    private static final LlamaModel.Weights EMBEDDING_WEIGHTS = LlamaModel.Weights.QWEN3_EMBEDDING_0_6B;

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new LlamaProvider(shared, FornaxHub.standard());
        }
    }

    LlamaProvider(Shared shared, FornaxHub hub) {
        super(shared, EnumSet.of(Capability.CHAT, Capability.VISION, Capability.EMBEDDING),
                Map.of(EMBEDDING, EMBEDDING_WEIGHTS.repo + ":" + EMBEDDING_WEIGHTS.modelFile), hub);
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    /**
     * A chat model with its mmproj when it is a vision model, or an embedding model, both with the server's default
     * context (8192 tokens; an embedding model's grows to it only as a text needs it).
     */
    @Override protected AutoCloseable load(Found f) {
        String gguf = f.file("gguf").toString();
        int context = LlamaModel.defaultContext(LlamaModel.Mode.CHAT);
        boolean vision = f.set() != null && f.set().kind() == Kind.VISION;
        return switch (f.use()) {
            case CHAT -> new LlamaModel(gguf, vision ? f.file("mmproj").toString() : null, -1, context);
            case EMBEDDING -> new LlamaModel(gguf, -1, context, LlamaModel.Mode.EMBED);
            default -> throw new IllegalStateException(f.id() + ": llama.cpp loads no model for " + f.use() + " here");
        };
    }

    @Override protected void stop(AutoCloseable model) { ((LlamaModel) model).cancel(); }

    /** The request {@code chatJson} takes for these messages: what the server sends it for a request with only them. */
    static String request(List<Message> messages) { return Json.write(Map.of("messages", Requests.messages(messages))); }

    /** {@code chatJson}'s reply as a {@link Reply}: its content, finish reason and usage, as the server gives them. */
    static Reply reply(String json) {
        Object r = Json.parse(json);
        Map<String, Object> usage = Json.map(Json.get(r, "usage"));
        return new Reply(Json.get(r, "message", "content") instanceof String s ? s : "",
                Json.get(r, "finish_reason") instanceof String f ? f : null,
                usage == null ? 0 : whole(usage.get("prompt_tokens")), usage == null ? 0 : whole(usage.get("completion_tokens")));
    }

    private static int whole(Object n) { return n instanceof Number x ? x.intValue() : 0; }

    /**
     * A failure the request caused (a prompt longer than the context, ...) as an {@link IllegalArgumentException}, as a
     * server's 400 is to its client, with the server's message; the engine's own failures as they are.
     */
    static RuntimeException chatError(IllegalStateException e) {
        return EngineFailure.byRequest(e) ? new IllegalArgumentException(EngineFailure.withoutCode(e), e) : e;
    }

    /**
     * An embedding's failure as an {@link IllegalArgumentException} (a text longer than the context is the request's
     * fault, as on a server), with the message a server's 400 gives: the engine's without its code. A model that failed
     * ({@link ModelFailedException}: the GPU, not the request) stays as it is, for {@code InProcessProvider} to tell
     * as fornax-api's, as the server tells it with a 503.
     */
    static RuntimeException embedError(IllegalStateException e) {
        if (e instanceof ModelFailedException failed) return failed;
        return new IllegalArgumentException(EngineFailure.withoutCode(e), e);
    }

    /** A chat or embedding model: every interface llama.cpp has, its traits saying which it may be used as. */
    final class Handle extends InProcessProvider.Handle implements Chat, Embedder {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public Reply chat(List<Message> messages) {
            need(Capability.CHAT);
            String request = request(messages);
            return call(id(), Capability.CHAT, (LlamaModel m) -> {
                try { return reply(m.chatJson(request, null)); }
                catch (IllegalStateException e) { throw chatError(e); }
            });
        }

        /** Cancelling the future stops the answer: the engine's own future is cancelled, as a server's request is. */
        @Override public CompletableFuture<Reply> chatAsync(List<Message> messages) {
            need(Capability.CHAT);
            String request = request(messages);
            return callAsync(id(), Capability.CHAT, (LlamaModel m, CompletableFuture<Reply> out) -> {
                CompletableFuture<String> engine = m.chatJsonAsync(request);
                out.whenComplete((r, e) -> { if (out.isCancelled()) engine.cancel(true); });
                try { return reply(engine.join()); }
                catch (CompletionException e) {
                    if (e.getCause() instanceof IllegalStateException ise) throw chatError(ise);
                    if (e.getCause() instanceof RuntimeException re) throw re;
                    throw e;
                }
            });
        }

        /** A text longer than the context is the request's fault, as on a server: every engine failure here is. */
        @Override public Embeddings embed(List<String> texts) {
            need(Capability.EMBEDDING);
            List<String> checked = Requests.texts(texts);
            return call(id(), Capability.EMBEDDING, (LlamaModel m) -> {
                LlamaModel.Embeddings e;
                try { e = m.embeddings(checked, LlamaModel.EmbedOptions.DEFAULT); }
                catch (IllegalStateException x) { throw embedError(x); }
                return new Embeddings(e.vectors(), e.tokens());
            });
        }
    }
}
