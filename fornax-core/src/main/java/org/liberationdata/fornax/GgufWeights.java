package org.liberationdata.fornax;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The bytes of a GGUF language model that llama.cpp must put in GPU memory when every layer goes there, read from the
 * headers of its files. It is the least it can be: the layers' tensors, and not
 * <ul>
 *   <li>the token embeddings, which stay on the CPU, where they can be read from the file;</li>
 *   <li>the layers that predict ahead ({@code nextn_predict_layers}, the last ones), which may be skipped;</li>
 *   <li>a tensor over 4 GiB, which llama.cpp may read as it is used.</li>
 * </ul>
 */
final class GgufWeights {
    private GgufWeights() {}

    private static final int STRING = 8, ARRAY = 9;
    private static final int[] SIZE = {1, 1, 2, 2, 4, 4, 4, 1, 0, 0, 8, 8, 8};
    private static final long MAX_STRING = 1 << 20, MAX_TENSORS = 1 << 20, READ_AS_USED = 4L << 30;
    private static final Pattern LAYER = Pattern.compile("blk\\.(\\d{1,9})\\..*"), SPLIT = Pattern.compile("(.*-)(\\d{5})(-of-(\\d{5})\\.gguf)");

    /** Every file of the model gguf is, or is the first of. */
    static List<Path> files(Path gguf) {
        Matcher m = SPLIT.matcher(gguf.getFileName().toString());
        if (!m.matches()) return List.of(gguf);
        List<Path> out = new ArrayList<>();
        for (int i = 1, n = Integer.parseInt(m.group(4)); i <= n; i++) out.add(gguf.resolveSibling(m.group(1) + "%05d".formatted(i) + m.group(3)));
        return out.isEmpty() ? List.of(gguf) : out;
    }

    /** The bytes; 0 when the files can't be read as a GGUF model's, so nothing is known. */
    static long onGpu(Path gguf) {
        try {
            List<Tensor> all = new ArrayList<>();
            long[] layers = {0, 0};   // all of them, and the last that predict ahead
            for (Path f : files(gguf)) read(f, all, layers);
            long end = layers[0] - layers[1], bytes = 0;
            for (Tensor t : all) {
                Matcher m = LAYER.matcher(t.name);
                if (m.matches() && Long.parseLong(m.group(1)) < end && t.bytes <= READ_AS_USED) bytes += t.bytes;
            }
            return bytes;
        } catch (IOException | IllegalArgumentException | ArithmeticException e) {
            return 0;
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
                    else if (key.endsWith(".block_count")) layers[0] = v;
                    else if (key.endsWith(".nextn_predict_layers")) layers[1] = v;
                } else in.skipValue(type);
            }
            List<String> names = new ArrayList<>();
            List<Long> offsets = new ArrayList<>();
            for (long t = 0; t < tensors; t++) {
                names.add(in.string());
                in.skip(Math.multiplyExact(in.u32(), 8L) + 4);   // the dimensions and the type
                offsets.add(in.length());
            }
            long data = Math.ceilDiv(in.at, align) * align;
            long[] sorted = offsets.stream().mapToLong(o -> o).sorted().toArray();
            for (int t = 0; t < names.size(); t++) {
                long from = offsets.get(t);
                int next = java.util.Arrays.binarySearch(sorted, from) + 1;
                long to = next < sorted.length ? sorted[next] : size - data;
                if (to < from || to > size - data) throw new IOException("a tensor past the end of the file");
                out.add(new Tensor(names.get(t), to - from));
            }
        }
    }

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

        String string() throws IOException {
            long n = length();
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
