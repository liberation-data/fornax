package org.liberationdata.fornax.api;

/** What was said, and the language it was taken to be in (null where the model doesn't say). */
public record Transcription(String text, String language) {}
