package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a {@link Transcriber} does wherever its model runs: {@link InProcessTranscriberIT} and
 * {@link RemoteTranscriberIT}. The audio is Kokoro's, made in-process for both.
 */
abstract class TranscriberContract {

    /** The Fornax the model runs through, opened once for the class. */
    abstract Fornax fornax();

    Transcriber transcriber() { return fornax().transcriber(Sides.TRANSCRIPTION); }

    /** Its words in lower case without punctuation, which whisper may place differently from run to run. */
    static String words(Transcription t) { return t.text().toLowerCase(Locale.ROOT).replaceAll("[.,!?]", ""); }

    @Test
    void writesDownWhatIsSaidAndItsLanguageAsACode() {
        Audio a = Sides.speech();
        Transcription t = transcriber().transcribe(a.left(), a.sampleRate());
        assertTrue(words(t).contains(Sides.SPOKEN), t.text());
        assertEquals(t.text().strip(), t.text());
        assertEquals("en", t.language());
    }

    @Test
    void takesTheLanguageItIsTold() {
        Audio a = Sides.speech();
        Transcription t = transcriber().transcribe(a.left(), a.sampleRate(), "en");
        assertTrue(words(t).contains("speech becomes text"), t.text());
        assertEquals("en", t.language());
    }

    @Test
    void refusesAudioItCantTake() {
        assertThrows(IllegalArgumentException.class, () -> transcriber().transcribe(new float[0], 16000));
        assertThrows(IllegalArgumentException.class, () -> transcriber().transcribe(new float[16000], 1));
        assertThrows(IllegalArgumentException.class, () -> transcriber().transcribe(new float[] {Float.NaN}, 16000));
        var unknown = assertThrows(IllegalArgumentException.class, () -> transcriber().transcribe(new float[16000], 16000, "xx"));
        assertEquals("unknown language: xx", unknown.getMessage());
    }

    @Test
    void isATranscriberAndNoMore() {
        Model m = fornax().open(Sides.TRANSCRIPTION);
        assertTrue(m.is(Transcriber.class));
        assertFalse(m.is(Chat.class));
    }
}
