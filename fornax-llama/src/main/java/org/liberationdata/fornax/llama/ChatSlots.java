package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelSet.Kind;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongBiFunction;

/**
 * How many chat requests a language model takes at once, and what its KV cache for them costs: one rule for Fornax4j
 * Server's routes and fornax-llama's in-process provider, which lease the same models from the same kind of pool, so
 * a model counts the same against the budget whichever loads it.
 *
 * <p>Internal plumbing for Fornax4j's own modules, public only because the server is another module; it may change in
 * any release.
 */
public final class ChatSlots {
    private final int contextSize;
    private final int parallel;
    private final ToLongBiFunction<String, Integer> kvCacheBytes;
    /** Each model with slots' KV cache, by GGUF and slots: read from its header once, not on every request. */
    private final Map<String, Long> kvBytes = new ConcurrentHashMap<>();

    /**
     * @param contextSize each slot's context in tokens
     * @param parallel    the slots a chat model is loaded with ({@code parallel}, 1 for none)
     */
    public ChatSlots(int contextSize, int parallel) { this(contextSize, parallel, LlamaModel::kvCacheBytes); }

    /** With the KV cache's size worked out by {@code kvCacheBytes} (GGUF, context tokens): the engine's, but in tests. */
    ChatSlots(int contextSize, int parallel, ToLongBiFunction<String, Integer> kvCacheBytes) {
        this.contextSize = contextSize;
        this.parallel = parallel;
        this.kvCacheBytes = kvCacheBytes;
    }

    /**
     * A model's slots: {@code parallel} for a chat model, except a vision model, whose images a model with slots can't
     * take; 1 for the rest (embeddings run one call at a time).
     */
    public int slots(Found f) {
        return f.use() == Capability.CHAT && !(f.set() != null && f.set().kind() == Kind.VISION) ? parallel : 1;
    }

    /**
     * The KV cache a model loaded with {@code slots} slots holds besides its weights, each with {@code contextSize}
     * tokens, worked out from its GGUF's header once a model. 0 for one slot: the pool counts such a model by its files
     * alone, as the server always has.
     */
    public long kvBytes(Found f, int slots) {
        if (slots <= 1) return 0;
        String gguf = f.file("gguf").toString();
        return kvBytes.computeIfAbsent(gguf + "#" + slots, k -> kvCacheBytes.applyAsLong(gguf, contextSize * slots));
    }
}
