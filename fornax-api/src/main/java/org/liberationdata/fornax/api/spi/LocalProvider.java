package org.liberationdata.fornax.api.spi;

import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelInfo;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Runs models in-process for {@link org.liberationdata.fornax.api.Fornax}: each engine module has one (fornax-llama
 * for chat and embeddings, fornax-whisper for transcription, ...), found through {@link java.util.ServiceLoader} as
 * a {@link Factory}, so an app that only chats carries only llama's engine.
 */
public interface LocalProvider extends AutoCloseable {

    /** Makes the provider for one {@code Fornax}; a no-argument constructor, for {@link java.util.ServiceLoader}. */
    interface Factory {
        /**
         * The provider for a {@code Fornax} opened with {@code config}, which {@code Fornax.close()} closes.
         *
         * @param shared what the providers of this {@code Fornax} share (one memory budget for the models they load),
         *               the same for every factory it calls, and closed by it after them
         */
        LocalProvider create(FornaxConfig config, Shared shared);
    }

    /**
     * State one {@code Fornax} keeps for all its providers, one of each type: so the engines it runs in-process share
     * what one application has, such as one pool of loaded models within one memory budget, while another
     * {@code Fornax} has its own. {@code Fornax.close()} closes it after every provider, in reverse order of making.
     * Thread-safe.
     */
    interface Shared {
        /**
         * The state of this type, made with {@code make} by the first provider to ask (at most once), else the one
         * made already.
         *
         * @throws IllegalStateException once its {@code Fornax} is closed
         */
        <T extends AutoCloseable> T get(Class<T> type, Supplier<T> make);
    }

    /** The traits it can run at all, whatever the model: to say which module to add when none can. */
    Set<Capability> capabilities();

    /**
     * The model by this name, or null if it isn't one this provider runs. Nothing loads until a call.
     *
     * @throws IllegalArgumentException for a model of a kind it runs that it can't run (Qwen3-ASR for whisper's
     *                                  transcription): {@code Fornax.open} asks no other provider
     */
    Model open(String id);

    /** The models it would run here. */
    List<ModelInfo> models();

    /**
     * Cuts off its calls under way and frees what it holds itself; models it keeps in its {@link Shared} state (the
     * pool) are unloaded when {@code Fornax.close()} closes that, after every provider.
     */
    @Override void close();
}
