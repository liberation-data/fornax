package org.liberationdata.fornax.api;

import java.util.List;

/** A model that turns text into vectors ({@link Capability#EMBEDDING}). Thread-safe. */
public interface Embedder extends Model {

    /**
     * One normalised vector per text, in order.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for no texts, an empty one (it has no
     *         tokens) or one with a NUL in it
     */
    Embeddings embed(List<String> texts);
}
