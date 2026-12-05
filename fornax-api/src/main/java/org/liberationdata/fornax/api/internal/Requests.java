package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.Message;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What every side of a capability interface refuses before it calls anything, and the request it builds, so a call
 * that fails in-process fails the same way on a Fornax4j Server, with the same exception and message: the client
 * refuses it before sending it, and the in-process providers before loading a model.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Requests {
    private Requests() {}

    /**
     * The sample rates audio to transcribe may have: telephone audio's to studio audio's. It is resampled to whisper's
     * 16 kHz, so the rate sizes the work: 1 Hz would be 16000 times the samples.
     */
    public static final int MIN_SAMPLE_RATE = 8000, MAX_SAMPLE_RATE = 384_000;

    /**
     * A chat's messages as OpenAI's chat completions (and the engine's {@code chatJson}) take them.
     *
     * @throws IllegalArgumentException for no messages
     */
    public static List<Object> messages(List<Message> messages) {
        if (messages.isEmpty()) throw new IllegalArgumentException("messages can't be empty");
        List<Object> out = new ArrayList<>();
        for (Message m : messages) out.add(Map.of("role", m.role(), "content", m.content()));
        return out;
    }

    /**
     * Texts to embed, refused as a Fornax4j Server refuses them: an empty string has no tokens to embed, and an engine
     * takes a C string, which a NUL would cut short.
     *
     * @throws IllegalArgumentException for no texts, or an empty one, or one with a NUL in it
     */
    public static List<String> texts(List<String> texts) {
        if (texts.isEmpty()) throw new IllegalArgumentException("texts can't be empty");
        for (String t : texts) {
            if (t.isEmpty()) throw new IllegalArgumentException("texts can't have an empty string: it has no tokens to embed");
            if (t.indexOf('\0') >= 0) throw new IllegalArgumentException("texts can't have a NUL character in them");
        }
        return List.copyOf(texts);
    }

    /**
     * Audio to transcribe, refused before it is sent or resampled. A sample no sound has (NaN, infinite, or past 2^32,
     * the engines' own bound) is refused here: in-process the engine refuses it, while the client's 16-bit WAV would
     * clip it to a number the server transcribes.
     *
     * @throws IllegalArgumentException for no samples, one no sound has, or a rate outside {@link #MIN_SAMPLE_RATE} to
     *         {@link #MAX_SAMPLE_RATE}
     */
    public static void audio(float[] samples, int sampleRate) {
        if (samples.length == 0) throw new IllegalArgumentException("samples can't be empty");
        for (int i = 0; i < samples.length; i++)
            if (!(Math.abs(samples[i]) <= 0x1p32f))   // false of NaN
                throw new IllegalArgumentException("sample " + i + " of the audio is " + samples[i]
                        + ", which is no sound: samples are numbers, from -1 to 1");
        if (sampleRate < MIN_SAMPLE_RATE || sampleRate > MAX_SAMPLE_RATE)
            throw new IllegalArgumentException("sampleRate must be from " + MIN_SAMPLE_RATE + " to " + MAX_SAMPLE_RATE
                    + " Hz, not " + sampleRate);
    }

    /**
     * The language to transcribe in, stripped, or null to detect it: blank is null, as a server's form field is.
     *
     * @throws IllegalArgumentException for one with a NUL in it, which would cut the engine's C string short
     */
    public static String language(String language) {
        if (language == null || language.isBlank()) return null;
        if (language.indexOf('\0') >= 0) throw new IllegalArgumentException("language has a NUL character in it");
        return language.strip();
    }
}
