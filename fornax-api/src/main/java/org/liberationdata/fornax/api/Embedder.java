package org.liberationdata.fornax.api;

import java.util.List;

/** A model that turns text into vectors ({@link Capability#EMBEDDING}). Thread-safe. */
public interface Embedder extends Model {

    /** One normalised vector per text, in order. */
    Embeddings embed(List<String> texts);
}
