package org.liberationdata.fornax.acestep;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.SingleModelEngine;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The shim exports every function of native/fornax_engine.h's contract, by its prefix (no model needed). */
class AceStepBindingsTest {
    @Test
    void bindsEveryFunction() {
        String dir = System.getProperty("fornax.library.path");
        assumeTrue(dir != null && new java.io.File(dir, System.mapLibraryName("fornax_acestep")).isFile(), "native library not built");
        // Binding needs no GPU, and CI runners have none: don't let Fornax's GPU check refuse the library.
        String allowCpu = System.setProperty("fornax.allowCpu", "true");
        try {
            assertDoesNotThrow(() -> SingleModelEngine.bind("fornax_acestep", "fornax_acestep"));
        } finally {
            if (allowCpu == null) System.clearProperty("fornax.allowCpu");
            else System.setProperty("fornax.allowCpu", allowCpu);
        }
    }
}
