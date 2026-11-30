package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryCheckTest {
    private static final long GB = 1_000_000_000L;
    private final List<String> said = new ArrayList<>();

    private void check(long atLeast, long likely, Memory.Room room) {
        MemoryCheck.check("m.gguf", new Memory.Need(atLeast * GB, likely * GB), Optional.ofNullable(room), said::add);
    }

    @Test void whatTheMachineCantHoldIsRefusedWithBothNumbers() {
        var e = assertThrows(ModelTooLargeException.class, () -> check(33, 40, new Memory.Room(20 * GB, 32 * GB)));
        assertTrue(e.getMessage().startsWith("m.gguf needs at least 33.0 GB of memory, and this machine has 32.0 GB"), e.getMessage());
    }

    @Test void whatDoesNotFitNowIsRefusedWithWhatIsFree() {
        var e = assertThrows(NotEnoughMemoryException.class, () -> check(21, 25, new Memory.Room(20 * GB, 32 * GB)));
        assertEquals(NotEnoughMemoryException.class, e.getClass());
        assertTrue(e.getMessage().startsWith("m.gguf needs at least 21.0 GB of memory, and 20.0 GB is free now"), e.getMessage());
    }

    @Test void aGuessOnlySaysSo() {
        check(1, 100, new Memory.Room(20 * GB, 32 * GB, 10 * GB));
        assertEquals(List.of("m.gguf may not fit: it needs about 100.0 GB of memory or more, and 10.0 GB is free"), said);
    }

    @Test void whatFitsSaysNothing() {
        check(1, 2, new Memory.Room(20 * GB, 32 * GB));
        assertEquals(List.of(), said);
    }

    @Test void memoryThatCantBeReadRefusesNothing() {
        check(1000, 1000, null);
        assertEquals(1, said.size());
        assertTrue(said.get(0).startsWith("couldn't check whether m.gguf fits"), said.get(0));
    }

    @Test void onlyWhatIsAllOnTheGpuCanBeRefused() {
        assertEquals(5, MemoryCheck.atLeast(-1, Optional.of(true), 5, 9));
        assertEquals(9, MemoryCheck.atLeast(-1, Optional.of(true), 10, 9));   // never more than the likely figure
        assertEquals(0, MemoryCheck.atLeast(0, Optional.of(true), 5, 9));
        assertEquals(0, MemoryCheck.atLeast(99, Optional.of(true), 5, 9));
        assertEquals(0, MemoryCheck.atLeast(-1, Optional.of(false), 5, 9));
        assertEquals(0, MemoryCheck.atLeast(-1, Optional.empty(), 5, 9));
    }

    @Test void whenItIsOffNothingIsSaidAndNothingRead() {
        java.nio.file.Path none = java.nio.file.Path.of("none.gguf");
        MemoryCheck.languageModel("fornax_no_such", none, List.of(), -1, () -> 0, said::add);
        MemoryCheck.files("fornax_no_such", "x", List.of(none), said::add);
        assertEquals(2, said.size());
        System.setProperty(MemoryCheck.PROPERTY, "off");
        try {
            MemoryCheck.languageModel("fornax_no_such", none, List.of(), -1, () -> { throw new AssertionError("read"); }, said::add);
            MemoryCheck.files("fornax_no_such", "x", List.of(none), said::add);
            assertTrue(MemoryCheck.most().isEmpty());
        } finally {
            System.clearProperty(MemoryCheck.PROPERTY);
        }
        assertEquals(2, said.size());
    }

    @Test void aGpuThatMayBeHiddenIsNotCertain() {
        for (String s : List.of("GGML_VK_VISIBLE_DEVICES", "GGML_DISABLE_VULKAN", "GGML_METAL_DEVICES", "GGML_METAL_BF16_DISABLE", "GGML_VK_FORCE_MAX_BUFFER_SIZE",
                "GGML_VK_FORCE_MAX_ALLOCATION_SIZE"))
            assertTrue(MemoryCheck.mayHideGpu(java.util.Map.of(s, "")), s);
        assertFalse(MemoryCheck.mayHideGpu(java.util.Map.of("PATH", "/bin")));
    }

    @Test void onlyOffTurnsItOff() {
        for (String s : List.of("off", "OFF", " off ")) assertTrue(MemoryCheck.off(s), s);
        for (String s : List.of("", "on", "false")) assertFalse(MemoryCheck.off(s), s);
        assertFalse(MemoryCheck.off(null));
    }

    @Test void aWorkersRefusalIsTheSameHere() throws Exception {
        for (Class<?> c : List.of(NotEnoughMemoryException.class, ModelTooLargeException.class))
            assertEquals("why", ((Exception) c.getConstructor(String.class).newInstance("why")).getMessage());
    }
}
