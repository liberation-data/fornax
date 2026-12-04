package org.liberationdata.fornax.onnx;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import org.liberationdata.fornax.Isolation;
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

    /**
     * A model over protobuf's 2 GB is refused from its size, before a byte of it is read into memory or ONNX Runtime
     * is loaded. A sparse file under build/ takes no disk (nor RAM, as /tmp might).
     */
    @Test
    void aModelOver2GbIsRefusedBeforeItIsRead() throws Exception {
        Path dir = Files.createDirectories(Path.of("build", "tmp", "huge-model"));
        Path f = dir.resolve("huge.onnx");
        try (var raf = new RandomAccessFile(f.toFile(), "rw")) {
            raf.setLength(Integer.MAX_VALUE + 1L);
        }
        try {
            var source = new OnnxModel.Source(new OnnxModel.Pinned(f, "0".repeat(64)), java.util.List.of());
            var e = assertThrows(ModelRefused.class,
                    () -> OnnxModel.open(source, OrtSession.Options.defaults(), Isolation.IN_PROCESS, n -> {}));
            assertTrue(e.getMessage().contains("over 2 GB"), e.getMessage());
        } finally {
            Files.deleteIfExists(f);
        }
    }
}
