package org.liberationdata.fornax.whisper;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.internal.Languages;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * fornax-api's transcription in-process, through whisper.cpp: with fornax-whisper on the classpath,
 * {@code Fornax.open()} runs a Whisper model (a catalogue alias such as {@code whisper-base.en}, a reference such as
 * {@code ggerganov/whisper.cpp:ggml-base.en.bin}, or a model file's path) as a {@link Transcriber}. Models load as
 * Fornax4j Server loads them, with DTW alignment for whisper.cpp's own files ({@link InProcessProvider} has the rest:
 * names, downloads, the pool, closing).
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}; use it through {@code Fornax}.
 */
public final class WhisperProvider extends InProcessProvider {

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new WhisperProvider(shared, FornaxHub.standard());
        }
    }

    WhisperProvider(Shared shared, FornaxHub hub) {
        super(shared, EnumSet.of(Capability.TRANSCRIPTION), Map.of(), hub);
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    @Override protected AutoCloseable load(Found f) {
        Path model = f.file("model");
        return new WhisperModel(model.toString(), WhisperModel.Alignment.ofFile(model), true);
    }

    @Override protected void stop(AutoCloseable model) { ((WhisperModel) model).cancel(); }

    /**
     * A transcript as a {@link Transcription}: its text stripped, and its language as a server's client reads it, the
     * code put through the server's name for it and back, so the two say the same.
     */
    static Transcription transcription(Transcript t) {
        return new Transcription(t.text().strip(), Languages.code(Languages.name(t.language())));
    }

    /** A Whisper model as a {@link Transcriber}. */
    final class Handle extends InProcessProvider.Handle implements Transcriber {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            need(Capability.TRANSCRIPTION);
            Requests.audio(samples, sampleRate);
            var options = WhisperModel.Options.DEFAULT.withLanguage(Requests.language(language));
            Audio audio = Audio.ofMono(samples, sampleRate);
            return call(id(), Capability.TRANSCRIPTION, (WhisperModel m) -> transcription(m.transcribe(audio, options)));
        }
    }
}
