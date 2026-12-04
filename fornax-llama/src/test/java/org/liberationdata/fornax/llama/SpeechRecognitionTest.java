package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Audio;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** How fornax transcribe and Fornax Studio hear audio with Qwen3-ASR, without the model: the pieces and the joining. */
class SpeechRecognitionTest {

    @Test void piecesAreMonoAtTheEncodersRateAndCutPastTheLongest() {
        var stereo = new Audio(new float[48000 * 2], new float[48000 * 2], 48000);
        var one = SpeechRecognition.pieces(stereo, 16000);
        assertEquals(1, one.size());
        assertEquals(16000, one.getFirst().sampleRate());
        assertEquals(2.0, one.getFirst().seconds(), 1e-9);
        assertArrayEquals(one.getFirst().left(), one.getFirst().right());

        var longer = SpeechRecognition.pieces(Audio.ofMono(new float[16000 * 500], 16000), 16000);
        assertEquals(3, longer.size());
        assertTrue(longer.stream().allMatch(p -> p.seconds() <= SpeechRecognition.PIECE_SECONDS), longer.toString());
        assertEquals(500, longer.stream().mapToDouble(Audio::seconds).sum(), 1e-6);
    }

    @Test void thePiecesTranscriptsAreJoinedAndEachIsSaid() {
        var pieces = List.of(Audio.ofMono(new float[160], 16000), Audio.ofMono(new float[160], 16000), Audio.ofMono(new float[160], 16000));
        var said = List.of(" Hello there. ", "", "General Kenobi.\n");
        List<String> heard = new ArrayList<>();
        int[] asked = {0};
        var t = SpeechRecognition.transcribe(pieces, piece -> new LlamaModel.Result(said.get(asked[0]++), 0, 3),
                (piece, n, r) -> heard.add(piece + "/" + n + " " + r.text().strip()));
        assertEquals("Hello there. General Kenobi.", t.text());   // the empty one left out, no doubled space
        assertEquals(3, t.pieces());
        assertEquals(List.of("1/3 Hello there.", "2/3 ", "3/3 General Kenobi."), heard);
        assertEquals("", SpeechRecognition.transcribe(List.of(), p -> fail(), null).text());
        assertEquals("Hi. Hi. Hi.", SpeechRecognition.transcribe(pieces, p -> new LlamaModel.Result("Hi.", 0, 3), null).text());
    }

    @Test void tooShortAndCutShort() {
        assertTrue(SpeechRecognition.tooShort(Audio.ofMono(new float[0], 16000)));
        assertTrue(SpeechRecognition.tooShort(Audio.ofMono(new float[1599], 16000)));
        assertFalse(SpeechRecognition.tooShort(Audio.ofMono(new float[1600], 16000)));
        assertEquals(new SpeechRecognition.Transcript("", 0),   // without asking the model: there is none
                SpeechRecognition.transcribe(null, Audio.ofMono(new float[1599], 16000), null));
        assertTrue(SpeechRecognition.cutShort(new LlamaModel.Result("…", 10, SpeechRecognition.OPTIONS.maxTokens())));
        assertFalse(SpeechRecognition.cutShort(new LlamaModel.Result("done.", 10, 3)));
        assertEquals(0f, SpeechRecognition.OPTIONS.temperature());
    }
}
