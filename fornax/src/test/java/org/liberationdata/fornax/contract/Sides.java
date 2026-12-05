package org.liberationdata.fornax.contract;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.server.FornaxServer;
import org.liberationdata.fornax.tts.TtsModel;
import org.liberationdata.fornax.whisper.WhisperModel;

import java.net.URI;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The two sides the contract runs on, and its models: the smallest the existing integration tests use, each skipped
 * (an assumption) unless it is in the Hugging Face cache, as nothing here downloads.
 */
final class Sides {
    private Sides() {}

    static final String CHAT = "qwen3-4b";
    static final String EMBEDDING = "qwen3-embedding-0.6b";
    static final String TRANSCRIPTION = "whisper-base.en";

    /** What the transcription contract's audio says ({@link #speech}), as {@link TranscriberContract#words} reads it. */
    static final String SPOKEN = "speech becomes text with a time for every word";

    static void assumeDownloaded(String model) {
        switch (model) {
            case CHAT -> assumeTrue(LlamaModel.Weights.QWEN3_4B.downloaded(), "not downloaded: " + LlamaModel.Weights.QWEN3_4B.downloadCommand());
            case EMBEDDING -> assumeTrue(LlamaModel.Weights.QWEN3_EMBEDDING_0_6B.downloaded(),
                    "not downloaded: " + LlamaModel.Weights.QWEN3_EMBEDDING_0_6B.downloadCommand());
            case TRANSCRIPTION -> {
                assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "not downloaded: " + WhisperModel.Weights.BASE_EN.downloadCommand());
                assumeTrue(TtsModel.Weights.KOKORO.downloaded(), "Kokoro, which speaks the audio, not downloaded: "
                        + TtsModel.Weights.KOKORO.downloadCommand());
            }
            default -> throw new IllegalArgumentException(model);
        }
    }

    /** Every model in this process, through the engine modules' providers. */
    static Fornax inProcess() { return Fornax.open(FornaxConfig.local()); }

    /** A Fornax4j Server in this process on a free port, started with the model (loaded now), as a test's fixture. */
    static FornaxServer server(String model) throws Exception {
        return FornaxServer.builder().port(0).model(model).budgetBytes(8L << 30).log(s -> {}).build().start();
    }

    /** Every model on that server, through fornax-api's client. */
    static Fornax client(FornaxServer server) {
        return Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + server.port())).build());
    }

    private static Audio speech;

    /** {@link #SPOKEN}, said by Kokoro at its own rate (24 kHz): made once, in-process, for both sides. */
    static synchronized Audio speech() {
        if (speech == null) {
            try (var tts = new TtsModel(TtsModel.Weights.KOKORO)) {
                speech = tts.speak("Speech becomes text, with a time for every word.", "af_heart");
            }
        }
        return speech;
    }
}
