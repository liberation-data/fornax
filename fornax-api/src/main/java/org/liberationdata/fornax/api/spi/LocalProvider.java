package org.liberationdata.fornax.api.spi;

import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelInfo;

import java.util.List;
import java.util.Set;

/**
 * Runs models in-process for {@link org.liberationdata.fornax.api.Fornax}: each engine module has one (fornax-llama
 * for chat and embeddings, fornax-whisper for transcription, ...), found through {@link java.util.ServiceLoader} as
 * a {@link Factory}, so an app that only chats carries only llama's engine.
 */
public interface LocalProvider extends AutoCloseable {

    /** Makes the provider for one {@code Fornax}; a no-argument constructor, for {@link java.util.ServiceLoader}. */
    interface Factory {
        /** The provider for a {@code Fornax} opened with {@code config}, which {@code Fornax.close()} closes. */
        LocalProvider create(FornaxConfig config);
    }

    /** The traits it can run at all, whatever the model: to say which module to add when none can. */
    Set<Capability> capabilities();

    /** The model by this name, or null if it isn't one this provider runs. Nothing loads until a call. */
    Model open(String id);

    /** The models it would run here. */
    List<ModelInfo> models();

    /** Unloads what it loaded. */
    @Override void close();
}
