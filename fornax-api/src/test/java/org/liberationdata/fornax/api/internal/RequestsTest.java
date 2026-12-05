package org.liberationdata.fornax.api.internal;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Message;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RequestsTest {

    @Test
    void writesMessagesAsOpenAiDoes() {
        assertEquals(List.of(Map.of("role", "system", "content", "Be brief."), Map.of("role", "user", "content", "Hi")),
                Requests.messages(List.of(Message.system("Be brief."), Message.user("Hi"))));
        assertEquals("messages can't be empty", assertThrows(IllegalArgumentException.class, () -> Requests.messages(List.of())).getMessage());
    }

    @Test
    void refusesTextsAServerWould() {
        assertEquals(List.of("a", "b"), Requests.texts(List.of("a", "b")));
        assertEquals("texts can't be empty", assertThrows(IllegalArgumentException.class, () -> Requests.texts(List.of())).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Requests.texts(List.of("a", "")));
        assertThrows(IllegalArgumentException.class, () -> Requests.texts(List.of("a\0b")));
    }

    @Test
    void refusesAudioOutsideTheRatesTaken() {
        Requests.audio(new float[] {0}, Requests.MIN_SAMPLE_RATE);
        Requests.audio(new float[] {0}, Requests.MAX_SAMPLE_RATE);
        assertEquals("samples can't be empty", assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[0], 16000)).getMessage());
        assertEquals("sampleRate must be from 8000 to 384000 Hz, not 7999",
                assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[] {0}, 7999)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[] {0}, 384_001));
        assertEquals("sample 1 of the audio is NaN, which is no sound: samples are numbers, from -1 to 1",
                assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[] {0, Float.NaN}, 16000)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[] {Float.NEGATIVE_INFINITY}, 16000));
        Requests.audio(new float[] {2, -2}, 16000);   // past full scale, but taken, as the engine takes it
    }

    @Test
    void aBlankLanguageIsDetected() {
        assertNull(Requests.language(null));
        assertNull(Requests.language("  "));
        assertEquals("en", Requests.language(" en "));
        assertThrows(IllegalArgumentException.class, () -> Requests.language("en\0"));
    }
}
