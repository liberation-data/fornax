package org.liberationdata.fornax.sd;

import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The lost-device guard, with a fake fornax_compute_lost in place of the library's (no native library needed): a library
 * without the symbol is one whose device wasn't lost, and once the flag is set every check refuses with the message
 * the other engines give.
 */
class LostDeviceTest {

    /** A fake fornax_compute_lost: () -> boolean, reading {@code flag}. */
    private static MethodHandle fake(AtomicBoolean flag) throws ReflectiveOperationException {
        return MethodHandles.lookup().findVirtual(AtomicBoolean.class, "get", MethodType.methodType(boolean.class)).bindTo(flag);
    }

    @Test
    void aLibraryWithoutTheSymbolIsNotLost() {
        LostDevice none = new LostDevice(null);
        assertFalse(none.lost());
        assertDoesNotThrow(none::check);
    }

    @Test
    void aSetFlagRefusesWithTheLostMessage() throws Exception {
        AtomicBoolean flag = new AtomicBoolean();
        LostDevice d = new LostDevice(fake(flag));
        assertDoesNotThrow(d::check, "a device that wasn't lost lets a load or a run go on");
        flag.set(true);   // as a run during which the device was found lost, though it returned 0
        IllegalStateException e = assertThrows(IllegalStateException.class, d::check);
        assertEquals(LostDevice.MESSAGE, e.getMessage());
        assertTrue(e.getMessage().contains("restart the application"), "only a restart helps, and it says so");
        assertThrows(IllegalStateException.class, d::check, "and every later check refuses too");
    }

    @Test
    void theLibraryHasTheFlagAndItsDeviceWasntLost() {
        SdCallbacksTest.requireNatives();
        // a library built with 0025 exports it, as () -> bool: were the name or the type wrong, the guard would be off
        assertTrue(Sd.LOST.bound(), "libstable-diffusion exports fornax_compute_lost");
        assertFalse(Sd.LOST.lost());
        assertDoesNotThrow(Sd.LOST::check);
    }

    @Test
    void theMessageIsTheOtherEnginesOwn() {
        assertEquals("ggml_vulkan: the GPU device was lost; restart the application (an isolation worker restarts itself)",
                LostDevice.MESSAGE);
    }
}
