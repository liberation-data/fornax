package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.api.Message;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What every side of a capability interface refuses before it calls anything, and the request it builds, so a call
 * that fails in-process fails the same way on a Fornax4j Server, with the same exception and message: the client
 * refuses it before sending it, and the in-process providers before loading a model. A Fornax4j Server checks a
 * request with these too, where it has the same check, so its 400 says the same; a message names the server's field
 * ({@code n}, {@code cfg_scale}, {@code size}), which the Java API's names follow or (for a size) make plain.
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
        noNul(language, "language");
        return language.strip();
    }

    // ---- images ----

    /** The most images one request draws, as OpenAI's {@code n}. */
    public static final int MAX_IMAGES = 8;
    /** The most steps an image may take (Fornax's own setting; the models need 4 to 50). */
    public static final int MAX_STEPS = 100;
    /** The most pixels an image may have (4 megapixels: 2048 x 2048, or 4096 x 1024), the most the image models make well. */
    public static final int MAX_IMAGE_PIXELS = 2048 * 2048;

    /**
     * An image request, checked as a server checks it: every check below.
     *
     * @throws IllegalArgumentException for the first value refused
     */
    public static ImageRequest image(ImageRequest r) {
        prompt(r.prompt());
        imageSize(r.width(), r.height());
        imageCount(r.n());
        if (r.steps() != null) steps(r.steps());
        if (r.cfgScale() != null) cfgScale(r.cfgScale());
        if (r.seed() != null) seed(r.seed());
        return r;
    }

    /**
     * A prompt to draw. The engine takes a C string, which a NUL would cut short.
     *
     * @throws IllegalArgumentException for a blank prompt, or one with a NUL in it
     */
    public static String prompt(String prompt) {
        if (prompt == null || prompt.isBlank()) throw new IllegalArgumentException("prompt is required");
        noNul(prompt, "prompt");
        return prompt;
    }

    /**
     * An image's size: the diffusion models work in 16-pixel patches, and the pixels size the memory a run takes.
     *
     * @throws IllegalArgumentException for a side outside 64 to 4096 or not a multiple of 16, or more than
     *         {@link #MAX_IMAGE_PIXELS}
     */
    public static void imageSize(int width, int height) {
        if (width < 64 || height < 64 || width > 4096 || height > 4096 || width % 16 != 0 || height % 16 != 0)
            throw new IllegalArgumentException("size must be from 64 to 4096 a side, in multiples of 16");
        if ((long) width * height > MAX_IMAGE_PIXELS)
            throw new IllegalArgumentException("size can be at most " + MAX_IMAGE_PIXELS / (1 << 20)
                    + " megapixels (2048x2048, or 4096x1024)");
    }

    /** @throws IllegalArgumentException for fewer than 1 image or more than {@link #MAX_IMAGES} */
    public static void imageCount(long n) {
        if (n < 1) throw new IllegalArgumentException("n must be a whole number (1 or more)");
        if (n > MAX_IMAGES) throw new IllegalArgumentException("n can be at most " + MAX_IMAGES);
    }

    /** @throws IllegalArgumentException for fewer than 1 step or more than {@link #MAX_STEPS} */
    public static void steps(long steps) {
        if (steps < 1) throw new IllegalArgumentException("steps must be a whole number (1 or more)");
        if (steps > MAX_STEPS) throw new IllegalArgumentException("steps can be at most " + MAX_STEPS);
    }

    /**
     * An infinite scale is refused too: JSON has no infinity, so a client would send it as null, which a server takes as
     * the model's own, while in-process it would reach the engine.
     *
     * @throws IllegalArgumentException for a negative scale, NaN, or an infinite one
     */
    public static void cfgScale(double cfg) {
        if (!(cfg >= 0)) throw new IllegalArgumentException("cfg_scale must be 0 or more");
        if (Double.isInfinite(cfg)) throw new IllegalArgumentException("cfg_scale must be finite");
    }

    /**
     * A seed as a server takes it (its JSON seed is a whole number, 0 or more), so that a negative one isn't drawn
     * in-process when a server would refuse it.
     *
     * @throws IllegalArgumentException for a negative seed
     */
    public static void seed(long seed) {
        if (seed < 0) throw new IllegalArgumentException("seed must be a whole number (0 or more)");
    }

    // ---- speech ----

    /** The most characters one request speaks, as OpenAI's: speech is one request's text, not a book's. */
    public static final int MAX_SPEECH_INPUT = 4096;
    /** The speeds a speech may be asked for, as OpenAI's; 0 (the Java API's "not asked") is the model's own pace. */
    public static final float MIN_SPEED = 0.25f, MAX_SPEED = 4f;
    /** OpenAI's voice names, which its clients send by default: each gets the model's own default voice. */
    public static final Set<String> OPENAI_VOICES = Set.of("alloy", "ash", "ballad", "coral", "echo", "fable", "nova",
            "onyx", "sage", "shimmer", "verse", "marin", "cedar");

    /**
     * Text to speak, under the name its caller gives it ({@code text} in Java, a server's {@code input}).
     *
     * @throws IllegalArgumentException for blank text, more than {@link #MAX_SPEECH_INPUT} characters (code points), or
     *         a NUL in it
     */
    public static String speechText(String text, String name) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException(name + " is required");
        if (text.codePointCount(0, text.length()) > MAX_SPEECH_INPUT)
            throw new IllegalArgumentException(name + " can be at most " + MAX_SPEECH_INPUT + " characters; split longer text");
        noNul(text, name);
        return text;
    }

    /** @throws IllegalArgumentException for a speed outside {@link #MIN_SPEED} to {@link #MAX_SPEED}, other than 0 */
    public static float speed(float speed) {
        if (speed != 0 && !(speed >= MIN_SPEED && speed <= MAX_SPEED))
            throw new IllegalArgumentException("speed must be from 0.25 to 4");
        return speed;
    }

    /**
     * A voice as a request names it, checked before anything is looked up or loaded: fornax-tts reads {@code @<path>} as
     * a clip on this machine to speak like, which a caller (a server's client above all) has no business naming.
     *
     * @throws IllegalArgumentException for one with a NUL in it, or one that starts with {@code @}
     */
    public static String voice(String voice) {
        if (voice == null) return null;
        noNul(voice, "voice");
        if (voice.startsWith("@")) throw new IllegalArgumentException("voice must be the name of a voice, not a file");
        return voice;
    }

    /**
     * The voice to give the engine, once the model is loaded and its voices known: the model's own by that name, its
     * first for none or one of {@link #OPENAI_VOICES}, null if it has none. Nothing else gets through
     * ({@link #voice(String)}), not even a voice of the model's own that is named like a file.
     *
     * @throws IllegalArgumentException for a voice the model hasn't, naming those it has
     */
    public static String voice(String model, List<String> voices, String voice) {
        boolean byDefault = voice == null || OPENAI_VOICES.contains(voice.toLowerCase(Locale.ROOT)) && !voices.contains(voice);
        if (voices.isEmpty()) {
            if (!byDefault) throw new IllegalArgumentException(model + " has no voices: leave voice out");
            return null;
        }
        String v = byDefault ? voices.get(0) : voice;
        if (!voices.contains(v))
            throw new IllegalArgumentException(model + " has no voice " + v + "; its voices: " + String.join(", ", voices));
        return voice(v);
    }

    private static void noNul(String text, String name) {
        if (text.indexOf('\0') >= 0) throw new IllegalArgumentException(name + " has a NUL character in it");
    }
}
