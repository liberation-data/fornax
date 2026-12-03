package org.liberationdata.fornax.onnx;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** {@link OnnxModel}'s parts that need no runtime. */
class OnnxModelTest {

    @Test
    void aPinIsASha256InLowerCaseHex() {
        Path p = Path.of("model.onnx");
        new OnnxModel.Pinned(p, "ab".repeat(32));
        for (String pin : new String[] {"AB".repeat(32), "ab".repeat(31), "ab".repeat(32) + "0", "zz".repeat(32)}) {
            assertThrows(IllegalArgumentException.class, () -> new OnnxModel.Pinned(p, pin), pin);
        }
        assertThrows(NullPointerException.class, () -> new OnnxModel.Pinned(p, null));
    }
}
