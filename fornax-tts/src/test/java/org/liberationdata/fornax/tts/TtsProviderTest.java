package org.liberationdata.fornax.tts;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelFolders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-tts's provider without a model or the native library: what it opens and refuses. */
class TtsProviderTest {
    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    TtsProvider provider() {
        // the runtime a Fornax's first provider makes, but over a hub of the test's own
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new TtsProvider(shared);
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == TtsProvider.Factory.class));
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals(Set.of(Capability.SPEECH), fornax.speaker("kokoro").capabilities());
        }
    }

    @Test
    void opensSpeechSetsOnly() throws Exception {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.SPEECH), p.capabilities());
            assertEquals(Set.of(Capability.SPEECH), p.open("Kokoro").capabilities());
            assertNull(p.open("flux2-klein"));
            assertNull(p.open("whisper-base.en"));
            assertNull(p.open("ggml-org/Kokoro-82M-GGUF:F32"));   // a reference is one file: speech needs its mmproj too
            assertNull(p.open(Files.writeString(dir.resolve("kokoro.gguf"), "not loaded").toString()));
        }
    }

    @Test
    void refusesARequestBeforeLoadingAnything() {
        try (var p = provider()) {
            // no native library here: a call that got as far as loading would fail with UnsatisfiedLinkError
            Speaker s = p.open("kokoro").as(Speaker.class);
            assertEquals("text is required", assertThrows(IllegalArgumentException.class, () -> s.speak(" ")).getMessage());
            assertThrows(IllegalArgumentException.class, () -> s.speak("a".repeat(4097)));
            assertEquals("voice must be the name of a voice, not a file",
                    assertThrows(IllegalArgumentException.class, () -> s.speak("Hi", "@/some/clip.wav")).getMessage());
            assertEquals("speed must be from 0.25 to 4", assertThrows(IllegalArgumentException.class, () -> s.speak("Hi", null, 8)).getMessage());
        }
    }

    @Test
    void aClosedProviderRefusesCalls() {
        var p = provider();
        Speaker s = p.open("kokoro").as(Speaker.class);
        p.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> s.speak("Hi")).getMessage());
    }
}
