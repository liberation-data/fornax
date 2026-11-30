package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GgufWeightsTest {
    @TempDir Path dir;

    private final ByteArrayOutputStream head = new ByteArrayOutputStream();
    private int keys;

    private record T(String name, long offset, int type) {
        T(String name, long offset) { this(name, offset, 0); }
    }

    private void u32(long v) { head.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt((int) v).array()); }
    private void u64(long v) { head.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()); }
    private void str(String s) { u64(s.length()); head.writeBytes(s.getBytes(StandardCharsets.UTF_8)); }
    private void key(String k, int type) { str(k); u32(type); keys++; }
    private void number(String k, long v) { key(k, 4); u32(v); }

    /** The file, with data of that many bytes after the header, as a sparse file. */
    private Path file(String name, int align, long data, T... tensors) throws IOException {
        for (T t : tensors) { str(t.name); u32(2); u64(1); u64(1); u32(t.type); u64(t.offset); }
        byte[] rest = head.toByteArray();
        head.reset();
        u32(0x46554747); u32(3); u64(tensors.length); u64(keys);
        head.writeBytes(rest);
        Path p = Files.write(dir.resolve(name), head.toByteArray());
        long start = Math.ceilDiv(head.size(), align) * (long) align;
        try (var f = new java.io.RandomAccessFile(p.toFile(), "rw")) { f.setLength(start + data); }
        head.reset();
        keys = 0;
        return p;
    }

    @Test void theLayersAreCountedAndNotWhatStaysOnTheCpu() throws IOException {
        key("general.architecture", 8); str("qwen3");
        key("tokenizer.ggml.tokens", 9); u32(8); u64(2); str("a"); str("bc");
        key("tokenizer.ggml.scores", 9); u32(6); u64(3); u32(0); u32(0); u32(0);
        key("x.flag", 7); head.write(1);
        number("qwen3.block_count", 3);
        number("qwen3.nextn_predict_layers", 1);
        // out of order in the header, and layer 2 predicts ahead
        Path p = file("m.gguf", 32, 6400, new T("blk.1.a.weight", 3200), new T("token_embd.weight", 0), new T("blk.0.a.weight", 1600),
                new T("output.weight", 6336), new T("blk.2.a.weight", 4800));
        assertEquals(1600 + 1600, GgufWeights.onGpu(p));
    }

    /** The data starts where the file's own alignment says, wherever in it the header ends. */
    @Test void theAlignmentIsTheFiles() throws IOException {
        for (int pad = 1; pad <= 256; pad++) {
            number("general.alignment", 256);
            number("llama.block_count", 1);
            key("general.x", 8); str("x".repeat(pad));
            assertEquals(1000, GgufWeights.onGpu(file("m.gguf", 256, 1000, new T("blk.0.a", 0))), "padded by " + pad);
        }
    }

    @Test void theLastTensorEndsWithTheFile() throws IOException {
        number("general.alignment", 64);
        number("llama.block_count", 1);
        assertEquals(1000, GgufWeights.onGpu(file("m.gguf", 64, 1064, new T("output.weight", 0), new T("blk.0.a", 64))));
    }

    @Test void aTensorReadAsUsedIsNotCounted() throws IOException {
        number("llama.block_count", 1);
        long big = (4L << 30) + 32;
        assertEquals(64, GgufWeights.onGpu(file("m.gguf", 32, big + 64, new T("blk.0.lazy", 0), new T("blk.0.a", big))));
    }

    /** A Vulkan driver must allow a buffer of 1 GiB, and llama.cpp keeps a tensor past its limit on the CPU. */
    @Test void onlyATensorThatFitsInAnyBufferIsCounted() throws IOException {
        long gib = 1L << 30;
        number("llama.block_count", 1);
        assertEquals(gib, GgufWeights.onGpu(file("m.gguf", 32, 2 * gib + 32, new T("blk.0.a", 0), new T("blk.0.b", gib))));
    }

    @Test void aTypeThatStaysOnTheCpuIsNotCounted() throws IOException {
        for (int type : new int[]{34, 35, 99}) {   // TQ1_0 and TQ2_0, which CUDA and HIP don't run, and one yet to come
            number("llama.block_count", 1);
            assertEquals(64, GgufWeights.onGpu(file("m.gguf", 32, 1024, new T("blk.0.a", 0, type), new T("blk.0.b", 960, 12))));
        }
    }

    @Test void everyFileOfASplitModelIsCounted() throws IOException {
        number("llama.block_count", 2);
        Path first = file("m-00001-of-00002.gguf", 32, 320, new T("blk.0.a", 0));
        file("m-00002-of-00002.gguf", 32, 640, new T("blk.1.a", 0));
        assertEquals(List.of(first, dir.resolve("m-00002-of-00002.gguf")), GgufWeights.files(first));
        assertEquals(960, GgufWeights.onGpu(first));
        Files.delete(dir.resolve("m-00002-of-00002.gguf"));
        assertEquals(0, GgufWeights.onGpu(first));
    }

    @Test void theNamesOfASplitModelsFilesAreInPlainDigits() {
        var before = java.util.Locale.getDefault();
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG-u-nu-arab"));
        try {
            assertEquals(List.of(dir.resolve("m-00001-of-00002.gguf"), dir.resolve("m-00002-of-00002.gguf")),
                    GgufWeights.files(dir.resolve("m-00001-of-00002.gguf")));
        } finally {
            java.util.Locale.setDefault(before);
        }
    }

    /** A decision head's layers are counted apart from the model's. */
    @Test void onlyTheModelsOwnLayerCountIsRead() throws IOException {
        number("lfm2.block_count", 1);
        number("lfm2.decision.block_count", 2);
        assertEquals(64, GgufWeights.onGpu(file("m.gguf", 32, 128, new T("blk.0.a", 0), new T("blk.1.a", 64))));
        number("lfm2.block_count", 2);
        number("lfm2.decision.block_count", 1);
        assertEquals(128, GgufWeights.onGpu(file("m.gguf", 32, 128, new T("blk.0.a", 0), new T("blk.1.a", 64))));
    }

    @Test void nothingIsKnownOfAFileThatIsNotOneOrIsCut() throws IOException {
        assertEquals(0, GgufWeights.onGpu(dir.resolve("absent.gguf")));
        assertEquals(0, GgufWeights.onGpu(Files.writeString(dir.resolve("text.gguf"), "not a GGUF at all")));
        number("llama.block_count", 1);
        Path p = file("m.gguf", 32, 0, new T("blk.0.a", 0));
        byte[] all = Files.readAllBytes(p);
        for (int n = 0; n < all.length - 32; n++)
            assertEquals(0, GgufWeights.onGpu(Files.write(dir.resolve("cut.gguf"), java.util.Arrays.copyOf(all, n))), "cut at " + n);
        number("llama.block_count", 1);
        assertEquals(0, GgufWeights.onGpu(file("past.gguf", 32, 64, new T("blk.0.a", 96))));
        number("llama.block_count", 1);
        number("general.alignment", 0);
        assertEquals(0, GgufWeights.onGpu(file("align.gguf", 32, 64, new T("blk.0.a", 0))));
        number("llama.block_count", 1);
        key("general.x", 9); u32(9); u64(1);
        assertEquals(0, GgufWeights.onGpu(file("nested.gguf", 32, 64, new T("blk.0.a", 0))));
        number("llama.block_count", 1);
        key("general.x", 13);
        assertEquals(0, GgufWeights.onGpu(file("type.gguf", 32, 64, new T("blk.0.a", 0))));
        number("llama.block_count", 1);
        key("general.x", 8); u64(-1);
        assertEquals(0, GgufWeights.onGpu(file("length.gguf", 32, 64, new T("blk.0.a", 0))));
    }

    @Test void withoutALayerCountNothingIsKnown() throws IOException {
        assertEquals(0, GgufWeights.onGpu(file("m.gguf", 32, 64, new T("blk.0.a", 0))));
    }
}
