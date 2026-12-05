package org.liberationdata.fornax.api;

import java.util.List;

/** A model that turns text into vectors ({@link Capability#EMBEDDING}). Thread-safe. */
public interface Embedder extends Model {

    /**
     * One normalised vector per text, in order.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for no texts, an empty one (it has no
     *         tokens) or one with a NUL in it
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     */
    Embeddings embed(List<String> texts);
}
