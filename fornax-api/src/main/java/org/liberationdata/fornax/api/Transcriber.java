package org.liberationdata.fornax.api;

/**
 * A model that writes down speech ({@link Capability#TRANSCRIPTION}). Thread-safe. Audio is mono samples from -1 to 1
 * at their own rate; the model resamples it.
 */
public interface Transcriber extends Model {

    /** What is said in the audio, its language detected. */
    default Transcription transcribe(float[] samples, int sampleRate) { return transcribe(samples, sampleRate, null); }

    /** What is said in the audio; {@code language} (such as {@code en}) null to detect it. */
    Transcription transcribe(float[] samples, int sampleRate, String language);
}
