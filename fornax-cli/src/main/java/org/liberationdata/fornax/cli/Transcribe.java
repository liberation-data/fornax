package org.liberationdata.fornax.cli;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.cli.Args.UsageException;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.llama.LlamaModel.Message;
import org.liberationdata.fornax.whisper.WhisperModel;
import org.liberationdata.fornax.whisper.WhisperModel.Alignment;
import org.liberationdata.fornax.whisper.WhisperModel.Options;
import org.liberationdata.fornax.whisper.WhisperModel.Weights;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code fornax transcribe}: a WAV file to text, or to words with their times, with a whisper.cpp model; or to text
 * alone with Qwen3-ASR through llama.cpp, which is faster but times no words.
 */
final class Transcribe {
    static final Set<String> OPTIONS = Set.of("model", "language");
    static final Set<String> FLAGS = Set.of("words");
    static final String MODEL = "whisper-base.en";

    /** What Qwen3-ASR is asked, as llama-server's transcription endpoint asks it (LlamaModel.Weights.QWEN3_ASR_0_6B). */
    static final String ASK = "Transcribe audio to text";
    /**
     * The longest piece Qwen3-ASR hears at once. It takes a whole clip into its context, at 13 tokens a second, and
     * writes the transcript into the same context: 240 s is 3120 tokens of audio and, at speech's 3 to 4 tokens a second,
     * under 1000 of transcript, well inside {@link #ASR_CONTEXT}. Longer audio is cut at pauses
     * ({@link Audio#splitAtPauses}) and the pieces' transcripts joined.
     */
    static final double ASR_PIECE_SECONDS = 240;
    static final int ASR_CONTEXT = 8192;
    /**
     * Less audio than this has nothing in it to hear. Qwen3-ASR's preprocessor refuses no samples at all, so such a file
     * gets the empty transcript Whisper gives it (whisper.cpp skips input under 100 ms), without loading the model.
     */
    static final double ASR_MIN_SECONDS = 0.1;
    /** Greedy, as its model card runs it, with room for a piece's transcript and to spare. */
    static final LlamaModel.Options ASR_OPTIONS = LlamaModel.Options.DEFAULT.withTemperature(0).withMaxTokens(2048);

    static final String USAGE = """
            usage: fornax transcribe <audio.wav> [options]

            Prints what is said in a WAV file (any rate, mono or stereo; convert other formats first, e.g.
            ffmpeg -i in.mp3 in.wav). The model is pulled first if it isn't downloaded yet.

              --model M            whisper-base.en (default: English, small and fast), whisper-large-v3-turbo (99
                                   languages), org/name:file.bin or a path to a whisper.cpp model; or, for text only,
                                   qwen3-asr-0.6b (30 languages, about twice large-v3-turbo's speed) or qwen3-asr-1.7b
              --language xx        the language spoken (default: detected; an .en model hears English only). Whisper only
              --words              a line per word instead: start and end in seconds, then the word. Whisper only""";

    static int run(Args a, FornaxHub hub, PrintStream out, PrintStream err) throws IOException {
        String wav = a.positional(0);
        if (wav == null) throw new UsageException("which audio file?");
        if (a.positional().size() > 1) throw new UsageException("one audio file at a time, not " + a.positional());
        String spec = a.option("model", MODEL);
        boolean textOnly = textOnly(spec);
        if (textOnly && a.has("words"))
            throw new UsageException(spec + " gives text only, with no word times: --words needs a Whisper model (" + whisperIds() + ")");
        if (textOnly && a.option("language", null) != null)
            throw new UsageException(spec + " detects the language itself: --language is for a Whisper model (" + whisperIds() + ")");
        if (!textOnly && ModelCatalog.byName(spec).isEmpty() && spec.toLowerCase(Locale.ROOT).endsWith(".gguf"))
            throw new UsageException(spec + " isn't a whisper.cpp model; Qwen3-ASR loads by its alias (" + asrIds()
                    + "), which brings its mmproj");
        Path in = Path.of(wav);
        if (!Files.isRegularFile(in)) throw new Main.Failure("no such file: " + wav);
        Audio audio;
        try { audio = Audio.readWav(in.toFile()); }
        catch (IOException e) {
            throw new Main.Failure(wav + ": " + e.getMessage() + " (convert other formats first, e.g. ffmpeg -i in.mp3 in.wav)");
        }
        if (textOnly && !(audio.seconds() >= ASR_MIN_SECONDS)) {
            out.print("\n");
            out.flush();
            err.printf(Locale.ROOT, "[fornax] %.0f ms of audio: too short to hear anything in%n", audio.seconds() * 1000);
            return 0;
        }
        var m = Models.fetch(spec, Kind.TRANSCRIPTION, "transcribe", true, hub, err, Main.terminal());
        return textOnly ? qwen3Asr(m, audio, out, err) : whisper(m, audio, a, out, err);
    }

    private static int whisper(Models.Fetched m, Audio audio, Args a, PrintStream out, PrintStream err) {
        Options o = a.option("language", null) == null ? Options.DEFAULT : Options.DEFAULT.withLanguage(a.option("language", null));
        Path model = m.file("model");
        err.println("[fornax] loading " + m.name());
        long t0 = System.nanoTime();
        try (var stt = new WhisperModel(model.toString(), alignment(model), true)) {
            err.printf("[fornax] loaded in %s%n", Fmt.seconds(secs(t0)));
            long g0 = System.nanoTime();
            var t = stt.transcribe(audio, o);
            double s = secs(g0);
            out.print(a.has("words") ? t.wordsTsv() : t.text().strip() + "\n");
            out.flush();
            err.printf(Locale.ROOT, "[fornax] %s: %s of audio in %s (%.1fx real time), %d words%n", t.language(),
                    Fmt.seconds(audio.seconds()), Fmt.seconds(s), audio.seconds() / s, t.words().size());
        }
        return 0;
    }

    /** Qwen3-ASR: each piece of the audio (see {@link #ASR_PIECE_SECONDS}) in a chat of its own, the transcripts joined. */
    private static int qwen3Asr(Models.Fetched m, Audio audio, PrintStream out, PrintStream err) {
        err.println("[fornax] loading " + m.name());
        long t0 = System.nanoTime();
        try (var asr = new LlamaModel(m.file("gguf").toString(), m.file("mmproj").toString(), -1, ASR_CONTEXT)) {
            err.printf("[fornax] loaded in %s%n", Fmt.seconds(secs(t0)));
            long g0 = System.nanoTime();
            // what the model hears, mono at its encoder's rate, so the pieces cost no more than that
            int rate = asr.audioSampleRate();
            float[] mono = audio.sampleRate() == rate ? audio.mono() : Audio.resample(audio.mono(), audio.sampleRate(), rate);
            Audio heard = new Audio(mono, mono, rate);
            List<Audio> pieces = heard.splitAtPauses(ASR_PIECE_SECONDS);
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < pieces.size(); i++) {
                var r = asr.chat(List.of(Message.user(ASK, pieces.get(i))), ASR_OPTIONS);
                if (r.generatedTokens() >= ASR_OPTIONS.maxTokens())
                    err.printf("[fornax] warning: the transcript of piece %d of %d may be cut short (%d tokens)%n", i + 1,
                            pieces.size(), r.generatedTokens());
                String said = r.text().strip();
                if (!said.isEmpty()) text.append(text.isEmpty() ? "" : " ").append(said);
            }
            double s = secs(g0);
            out.print(text + "\n");
            out.flush();
            int words = text.isEmpty() ? 0 : text.toString().split("\\s+").length;
            err.printf(Locale.ROOT, "[fornax] %s of audio in %s (%.1fx real time), %d words%s%n", Fmt.seconds(audio.seconds()),
                    Fmt.seconds(s), audio.seconds() / s, words, pieces.size() > 1 ? ", in " + pieces.size() + " pieces" : "");
        }
        return 0;
    }

    /** Whether spec is a catalogue set that transcribes through llama.cpp (Qwen3-ASR): text, without word times. */
    static boolean textOnly(String spec) {
        return ModelCatalog.byName(spec).filter(s -> s.kind() == Kind.TRANSCRIPTION && !s.engine().equals("whisper.cpp")).isPresent();
    }

    private static String whisperIds() { return ids(true); }

    private static String asrIds() { return ids(false); }

    private static String ids(boolean whisper) {
        return ModelCatalog.of(Kind.TRANSCRIPTION).stream().filter(s -> s.engine().equals("whisper.cpp") == whisper)
                .map(ModelSet::id).collect(Collectors.joining(", "));
    }

    /** The DTW alignment heads for one of whisper.cpp's own files (word times within a frame or two), else none. */
    static Alignment alignment(Path model) {
        String name = model.getFileName().toString();
        for (Weights w : Weights.values()) if (w.file.equals(name)) return w.alignment;
        return Alignment.NONE;
    }

    private static double secs(long t) { return (System.nanoTime() - t) / 1e9; }
}
