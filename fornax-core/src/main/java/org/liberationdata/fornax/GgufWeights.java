package org.liberationdata.fornax;

import org.liberationdata.fornax.hub.GgufFiles;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The bytes of a GGUF language model that llama.cpp must put in GPU memory when every layer goes there, read from the
 * headers of its files. It is the least it can be: the layers' tensors, and not
 * <ul>
 *   <li>the token embeddings, which stay on the CPU, where they can be read from the file;</li>
 *   <li>the layers that predict ahead ({@code nextn_predict_layers}, the last ones), which may be skipped;</li>
 *   <li>a tensor over 1 GiB, which is all a Vulkan driver must allow in one buffer (past its limit llama.cpp keeps the
 *       tensor on the CPU), and over 4 GiB may be read as it is used;</li>
 *   <li>a tensor of a type that not every GPU backend runs (TQ1_0, say), which llama.cpp keeps on the CPU.</li>
 * </ul>
 */
final class GgufWeights {
    private GgufWeights() {}

    /** ggml's types that every GPU backend multiplies: F32 to IQ4_XS but the gone and Q8_1, Q8_K; IQ1_M, BF16, MXFP4. */
    private static final Set<Long> ON_GPU = Set.of(0L, 1L, 2L, 3L, 6L, 7L, 8L, 10L, 11L, 12L, 13L, 14L, 16L, 17L, 18L, 19L, 20L, 21L,
            22L, 23L, 29L, 30L, 39L);
    /** A sliding window (gemma3, gpt-oss) makes no difference: llama.cpp's default, which Fornax keeps, is a full cache for it. */
    private static final Set<String> KV_OF_EVERY_LAYER = Set.of("llama", "qwen2", "qwen2moe", "qwen3", "qwen3moe", "qwen3vl", "mistral3",
            "gemma3", "gpt-oss");
    private static final int STRING = 8, ARRAY = 9;
    private static final int[] SIZE = {1, 1, 2, 2, 4, 4, 4, 1, 0, 0, 8, 8, 8};
    private static final long MAX_STRING = 1 << 20, MAX_TENSORS = 1 << 20, LARGEST = 1L << 30, LAZY = 4L << 30;
    /** ggml's GGML_MAX_NAME: a tensor's name must be shorter, which also bounds what the names kept here take. */
    private static final long MAX_NAME = 64;
    private static final Pattern LAYER = Pattern.compile("blk\\.(\\d{1,9})\\..*");

    /** Every file of the model gguf is, or is the first of. */
    static List<Path> files(Path gguf) {
        List<Path> out = GgufFiles.allParts(List.of(gguf.getFileName().toString())).stream().map(gguf::resolveSibling).toList();
        return out.isEmpty() ? List.of(gguf) : out;
    }

    /** The bytes; 0 when the files can't be read as a GGUF model's, so nothing is known. */
    static long onGpu(Path gguf) { return onGpu(gguf, LARGEST); }

    /**
     * What is wanted there rather than certain to be: with the tensors up to 4 GiB, as a mixture of experts' are, which most
     * drivers allow, and the output matrix, which is the token embeddings again where a model has none of its own.
     */
    static long wanted(Path gguf) { return onGpu(gguf, LAZY); }

    private static long onGpu(Path gguf, long largest) {
        try {
            List<Tensor> all = new ArrayList<>();
            long[] layers = new long[4];   // all of them, the last that predict ahead; then kvOfEveryLayer's two
            for (Path f : files(gguf)) read(f, all, layers);
            long end = layers[0] - layers[1], bytes = 0;
            for (Tensor t : all) {
                Matcher m = LAYER.matcher(t.name);
                if (m.matches() && Long.parseLong(m.group(1)) < end && t.bytes <= largest) bytes += t.bytes;
            }
            if (largest > LARGEST && bytes > 0) {
                String output = all.stream().anyMatch(t -> t.name.equals("output.weight")) ? "output.weight" : "token_embd.weight";
                for (Tensor t : all) if (t.name.equals(output) && t.bytes <= largest) bytes += t.bytes;
            }
            return bytes;
        } catch (IOException | IllegalArgumentException | ArithmeticException e) {
            return 0;
        }
    }

    /**
     * Whether the KV cache is every layer's at one size, as it is estimated: an architecture llama.cpp's source says so
     * of, whose layers have the same number of heads, all but a quarter at most a cache. Not known to be, for any other or when the files can't be read.
     */
    static boolean kvOfEveryLayer(Path gguf) {
        try {
            long[] layers = new long[4];
            read(files(gguf).get(0), new ArrayList<>(), layers);   // llama.cpp goes by the first file's keys
            return layers[2] == 1 && layers[3] == 0 && layers[1] <= layers[0] / 4;   // those that predict ahead have none
        } catch (IOException | IllegalArgumentException | ArithmeticException e) {
            return false;
        }
    }

    private record Tensor(String name, long bytes) {}

    private static void read(Path file, List<Tensor> out, long[] layers) throws IOException {
        long size = Files.size(file);
        try (var in = new Counted(new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16)))) {
            if (in.u32() != 0x46554747L) throw new IOException("not a GGUF");
            in.u32();
            long tensors = in.length(), keys = in.length(), align = 32;
            if (tensors > MAX_TENSORS) throw new IOException(tensors + " tensors");
            for (long k = 0; k < keys; k++) {
                String key = in.string();
                int type = (int) in.u32();
                if (type == 4 || type == 5) {
                    long v = in.u32();
                    if (key.equals("general.alignment")) align = v;
                    else if (ofModel(key, ".block_count")) layers[0] = v;
                    else if (ofModel(key, ".nextn_predict_layers")) layers[1] = v;
                } else if (type == STRING && key.equals("general.architecture")) {
                    long n = in.length();
                    if (n > 64) in.skip(n);
                    else if (KV_OF_EVERY_LAYER.contains(in.string(n))) layers[2] = 1;
                } else {
                    if (type == ARRAY && (ofModel(key, ".attention.head_count") || ofModel(key, ".attention.head_count_kv"))) layers[3] = 1;
                    in.skipValue(type);
                }
            }
            List<String> names = new ArrayList<>();
            List<Long> offsets = new ArrayList<>(), types = new ArrayList<>();
            for (long t = 0; t < tensors; t++) {
                long name = in.length();
                if (name >= MAX_NAME) throw new IOException("a tensor name of " + name + " bytes");
                names.add(in.string(name));
                in.skip(Math.multiplyExact(in.u32(), 8L));   // the dimensions
                types.add(in.u32());
                offsets.add(in.length());
            }
            long data = Math.ceilDiv(in.at, align) * align;
            long[] sorted = offsets.stream().mapToLong(o -> o).sorted().toArray();
            for (int t = 0; t < names.size(); t++) {
                long from = offsets.get(t);
                int next = java.util.Arrays.binarySearch(sorted, from) + 1;
                long to = next < sorted.length ? sorted[next] : size - data;
                if (to < from || to > size - data) throw new IOException("a tensor past the end of the file");
                boolean alone = (next < 2 || sorted[next - 2] < from) && (next >= sorted.length || to > from);   // no other starts here
                out.add(new Tensor(names.get(t), alone && ON_GPU.contains(types.get(t)) ? to - from : 0));
            }
        }
    }

    /** Whether the key is the architecture's own, and not a part's ({@code lfm2.decision.block_count}). */
    private static boolean ofModel(String key, String name) { return key.endsWith(name) && key.indexOf('.') == key.length() - name.length(); }

    /** The header's values, and how far into the file they are. */
    private static final class Counted implements AutoCloseable {
        private final DataInputStream in;
        long at;

        Counted(DataInputStream in) { this.in = in; }

        long u32() throws IOException { at += 4; return Integer.toUnsignedLong(Integer.reverseBytes(in.readInt())); }

        long length() throws IOException {
            at += 8;
            long n = Long.reverseBytes(in.readLong());
            if (n < 0) throw new IOException("a length of " + Long.toUnsignedString(n));
            return n;
        }

        String string() throws IOException { return string(length()); }

        String string(long n) throws IOException {
            if (n > MAX_STRING) throw new IOException("a string of " + n + " bytes");
            byte[] b = new byte[(int) n];
            in.readFully(b);
            at += n;
            return new String(b, StandardCharsets.UTF_8);
        }

        void skipValue(int type) throws IOException {
            if (type == STRING) { skip(length()); return; }
            if (type != ARRAY) { skip(size(type)); return; }
            int of = (int) u32();
            long n = length();
            if (of == ARRAY) throw new IOException("an array of arrays");
            if (of == STRING) for (long i = 0; i < n; i++) skip(length());
            else skip(Math.multiplyExact(n, (long) size(of)));
        }

        private static int size(int type) throws IOException {
            if (type < 0 || type >= SIZE.length) throw new IOException("a value of type " + type);
            return SIZE[type];
        }

        void skip(long n) throws IOException {
            try { in.skipNBytes(n); } catch (EOFException e) { throw new IOException("cut short", e); }
            at += n;
        }

        @Override public void close() throws IOException { in.close(); }
    }
}
