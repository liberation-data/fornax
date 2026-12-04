package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.llama.LlamaModel.Message;

import java.util.List;
import java.util.function.Function;

/**
 * Speech to text with Qwen3-ASR ({@link LlamaModel.Weights#QWEN3_ASR_0_6B}) through {@link LlamaModel}, as
 * {@code fornax transcribe} and Fornax Studio run it, so the two ask the same thing, within the same limits: the prompt,
 * the context to load the model with, the longest piece of audio it hears at once, and long audio cut at pauses with the
 * pieces' transcripts joined. Text alone: Qwen3-ASR times no words, and detects the language itself.
 */
public final class SpeechRecognition {
    private SpeechRecognition() {}

    /** What Qwen3-ASR is asked, as llama-server's transcription endpoint asks it. */
    public static final String ASK = "Transcribe audio to text";
    /**
     * The longest piece Qwen3-ASR hears at once. It takes a whole clip into its context, at 13 tokens a second, and
     * writes the transcript into the same context: 240 s is 3120 tokens of audio and, at speech's 3 to 4 tokens a second,
     * under 1000 of transcript, well inside {@link #CONTEXT}. Longer audio is cut at pauses ({@link Audio#splitAtPauses})
     * and the pieces' transcripts joined.
     */
    public static final double PIECE_SECONDS = 240;
    /** The context to load the model with: {@code new LlamaModel(gguf, mmproj, -1, CONTEXT)}. */
    public static final int CONTEXT = 8192;
    /**
     * Less audio than this has nothing in it to hear. Qwen3-ASR's preprocessor refuses no samples at all, so such audio
     * gets the empty transcript Whisper gives it (whisper.cpp skips input under 100 ms); a caller can check it before
     * loading the model.
     */
    public static final double MIN_SECONDS = 0.1;
    /** Greedy, as its model card runs it, with room for a piece's transcript and to spare. */
    public static final LlamaModel.Options OPTIONS = LlamaModel.Options.DEFAULT.withTemperature(0).withMaxTokens(2048);

    /** Hears about each piece once it is transcribed: its number (from 1), how many there are, and the model's result. */
    public interface Listener {
        void piece(int piece, int pieces, LlamaModel.Result result);
    }

    /** What was heard: the pieces' transcripts, stripped and joined by a space (the empty ones left out), and how many pieces. */
    public record Transcript(String text, int pieces) {}

    /** Whether the audio is too short to hear anything in ({@link #MIN_SECONDS}): its transcript is empty. */
    public static boolean tooShort(Audio audio) { return !(audio.seconds() >= MIN_SECONDS); }

    /**
     * The audio's transcript, from a model loaded with Qwen3-ASR's audio mmproj: each piece (see {@link #pieces}) in a
     * chat of its own. Audio {@link #tooShort} is the empty transcript, in no pieces, without asking the model.
     *
     * @param listener told about each piece, or null
     */
    public static Transcript transcribe(LlamaModel asr, Audio audio, Listener listener) {
        if (tooShort(audio)) return new Transcript("", 0);
        return transcribe(pieces(audio, asr.audioSampleRate()), piece -> asr.chat(List.of(Message.user(ASK, piece)), OPTIONS), listener);
    }

    /**
     * The pieces' transcripts joined, each piece heard by {@code hear}: for a caller with its own way to ask the model (a
     * pooled one, or a stand-in for it in a test).
     */
    public static Transcript transcribe(List<Audio> pieces, Function<Audio, LlamaModel.Result> hear, Listener listener) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < pieces.size(); i++) {
            LlamaModel.Result r = hear.apply(pieces.get(i));
            String said = r.text().strip();
            if (!said.isEmpty()) text.append(text.isEmpty() ? "" : " ").append(said);
            if (listener != null) listener.piece(i + 1, pieces.size(), r);
        }
        return new Transcript(text.toString(), pieces.size());
    }

    /**
     * The audio as Qwen3-ASR hears it: mono, at its encoder's sample rate ({@link LlamaModel#audioSampleRate()}), so the
     * pieces cost no more than that, in pieces of at most {@link #PIECE_SECONDS}, cut at pauses.
     */
    public static List<Audio> pieces(Audio audio, int sampleRate) {
        float[] mono = audio.sampleRate() == sampleRate ? audio.mono() : Audio.resample(audio.mono(), audio.sampleRate(), sampleRate);
        return new Audio(mono, mono, sampleRate).splitAtPauses(PIECE_SECONDS);
    }

    /** Whether the result's transcript may be cut short: it took every token {@link #OPTIONS} allows. */
    public static boolean cutShort(LlamaModel.Result result) { return result.generatedTokens() >= OPTIONS.maxTokens(); }
}
