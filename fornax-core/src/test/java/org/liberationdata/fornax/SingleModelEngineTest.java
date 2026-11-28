package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;

import java.lang.foreign.MemoryLayout.PathElement;

import static org.junit.jupiter.api.Assertions.*;

/** SingleModelEngine's side of native/fornax_engine.h, which needs no engine: the structs' layout and the output. */
class SingleModelEngineTest {
    @Test void theStructsAreLaidOutAsTheContractsCHeaderHasThem() {
        // fornax_engine_input {const float * samples; int64_t frames; int32_t channels; int32_t sample_rate;}
        assertEquals(24, SingleModelEngine.INPUT.byteSize());
        assertEquals(8, SingleModelEngine.INPUT.byteOffset(PathElement.groupElement("frames")));
        assertEquals(16, SingleModelEngine.INPUT.byteOffset(PathElement.groupElement("channels")));
        assertEquals(20, SingleModelEngine.INPUT.byteOffset(PathElement.groupElement("sample_rate")));
        // fornax_engine_output {char * json; float * samples; int64_t frames; int32_t channels; int32_t sample_rate;}
        assertEquals(32, SingleModelEngine.OUTPUT.byteSize());
        assertEquals(8, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("samples")));
        assertEquals(16, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("frames")));
        assertEquals(24, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("channels")));
        assertEquals(28, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("sample_rate")));
    }

    @Test void theCodesAreTheHeadersOwn() {
        assertEquals(1000, SingleModelEngine.CANCELLED);   // FORNAX_ENGINE_CANCELLED
        assertEquals(1001, SingleModelEngine.INVALID);     // FORNAX_ENGINE_INVALID
    }

    @Test void anOutputsPlanesBecomeStereoAudio() {
        float[] a = {1, 2}, b = {3, 4}, c = {5, 6};
        var out = new SingleModelEngine.Output("{}", new float[][] {a, b, c}, 44100);
        Audio first = out.audio();
        assertArrayEquals(a, first.left());
        assertArrayEquals(b, first.right());
        assertEquals(44100, first.sampleRate());
        Audio last = out.audio(2);   // a plane with none after it is mono: both sides
        assertArrayEquals(c, last.left());
        assertArrayEquals(c, last.right());
        assertNotSame(last.left(), last.right());
        assertThrows(IndexOutOfBoundsException.class, () -> out.audio(3));
        var none = new SingleModelEngine.Output(null, null, 0);
        assertEquals(0, none.planes().length);
        assertThrows(IndexOutOfBoundsException.class, none::audio);
    }

    @Test void aLibraryThatIsntThereIsAnUnsatisfiedLinkError() {
        assertThrows(UnsatisfiedLinkError.class, () -> SingleModelEngine.bind("fornax_no_such_engine", "fornax_no_such_engine"));
    }
}
