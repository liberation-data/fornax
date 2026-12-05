package org.liberationdata.fornax.api;

/** One normalised vector per text, in order, and the tokens the texts took. */
public record Embeddings(float[][] vectors, int tokens) {}
