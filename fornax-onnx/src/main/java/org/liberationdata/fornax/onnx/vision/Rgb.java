package org.liberationdata.fornax.onnx.vision;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * An 8-bit RGB image, row by row, three bytes a pixel: what the vision models' preprocessing starts from.
 *
 * <p>{@link #decode} checks an encoded image's size before decoding its pixels: the byte count first, then the width
 * and height its header gives, against {@link Limits}. A small file that claims a huge image is refused before memory is
 * allocated for it.
 *
 * @param width  pixels across
 * @param height pixels down
 * @param rgb    {@code width * height * 3} bytes
 */
public record Rgb(int width, int height, byte[] rgb) {

    /** The most an image may be: its encoded bytes, its width or height, and its pixels. */
    public record Limits(long maxBytes, int maxSide, long maxPixels) {
        /** 50 MB, 8192 a side, 40 megapixels: a large aerial tile, with room. */
        public static Limits standard() {
            return new Limits(50L * 1024 * 1024, 8192, 40_000_000L);
        }
    }

    /** An image over {@link Limits}, or one that can't be read. */
    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public Refused(String message) {
            super(message);
        }
    }

    public Rgb {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("an image needs a width and a height");
        if (rgb.length != (long) width * height * 3) throw new IllegalArgumentException("the pixels don't match the size");
    }

    /** Decodes a PNG or JPEG, within {@code limits}. */
    public static Rgb decode(byte[] encoded, Limits limits) {
        if (encoded.length > limits.maxBytes()) throw new Refused("the image is larger than allowed");
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(encoded))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw new Refused("the image isn't in a format Fornax reads");
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || w > limits.maxSide() || h > limits.maxSide() || (long) w * h > limits.maxPixels()) {
                    throw new Refused("the image's width or height is over the limit");
                }
                return of(reader.read(0));
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new Refused("the image can't be read");
        }
    }

    /**
     * The pixels of {@code image}, as RGB; alpha is dropped. An 8-bit grey image's values become each channel's as they
     * are, as Pillow's {@code convert("RGB")} makes them, not through Java's colour conversion, which takes grey as linear
     * and brightens it.
     */
    public static Rgb of(BufferedImage image) {
        int w = image.getWidth(), h = image.getHeight();
        byte[] out = new byte[Math.multiplyExact(Math.multiplyExact(w, h), 3)];
        var raster = image.getRaster();
        if (image.getColorModel().getColorSpace().getType() == java.awt.color.ColorSpace.TYPE_GRAY
                && raster.getSampleModel().getSampleSize(0) == 8) {
            for (int y = 0, o = 0; y < h; y++) {
                for (int x = 0; x < w; x++, o += 3) out[o] = out[o + 1] = out[o + 2] = (byte) raster.getSample(x, y, 0);
            }
            return new Rgb(w, h, out);
        }
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            image.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0, o = y * w * 3; x < w; x++, o += 3) {
                int p = row[x];
                out[o] = (byte) (p >> 16);
                out[o + 1] = (byte) (p >> 8);
                out[o + 2] = (byte) p;
            }
        }
        return new Rgb(w, h, out);
    }

    /**
     * Resized to {@code w} by {@code h}, as Pillow's {@code Image.resize(..., BILINEAR)} does it, which is what Hugging
     * Face's image processors call: a triangle filter whose support widens with the scale when shrinking (so it
     * averages, rather than skipping pixels), horizontal pass first, each pass rounded to 8 bits, with Pillow's 22-bit
     * fixed-point weights.
     */
    public Rgb resize(int w, int h) {
        if (w == width && h == height) return this;
        byte[] horizontal = pass(rgb, width, height, w, true);
        return new Rgb(w, h, pass(horizontal, w, height, h, false));
    }

    private static final int PRECISION_BITS = 32 - 8 - 2;

    /** One of Pillow's two separable passes: along x ({@code across}) or along y. */
    private static byte[] pass(byte[] in, int inW, int inH, int outSize, boolean across) {
        int inSize = across ? inW : inH;
        double scale = (double) inSize / outSize;
        double filterScale = Math.max(scale, 1.0);
        double support = 1.0 * filterScale;   // the triangle filter's support is 1
        int window = (int) Math.ceil(support) * 2 + 1;
        int[] starts = new int[outSize], counts = new int[outSize];
        int[][] weights = new int[outSize][window];
        for (int o = 0; o < outSize; o++) {
            double center = (o + 0.5) * scale;
            int min = Math.max((int) (center - support + 0.5), 0);
            int max = Math.min((int) (center + support + 0.5), inSize) - min;
            double[] k = new double[max];
            double total = 0;
            for (int i = 0; i < max; i++) {
                double v = triangle((i + min - center + 0.5) / filterScale);
                k[i] = v;
                total += v;
            }
            for (int i = 0; i < max; i++) {
                double v = total != 0 ? k[i] / total : 0;
                // Pillow rounds half away from zero when it makes the fixed-point weights
                weights[o][i] = (int) (v < 0 ? -0.5 + v * (1 << PRECISION_BITS) : 0.5 + v * (1 << PRECISION_BITS));
            }
            starts[o] = min;
            counts[o] = max;
        }
        int outW = across ? outSize : inW, outH = across ? inH : outSize;
        byte[] out = new byte[outW * outH * 3];
        int half = 1 << (PRECISION_BITS - 1);
        for (int y = 0; y < outH; y++) {
            for (int x = 0; x < outW; x++) {
                int o = across ? x : y;
                for (int c = 0; c < 3; c++) {
                    long acc = half;
                    for (int i = 0; i < counts[o]; i++) {
                        int src = starts[o] + i;
                        int idx = across ? (y * inW + src) * 3 + c : (src * inW + x) * 3 + c;
                        acc += (long) (in[idx] & 0xff) * weights[o][i];
                    }
                    long v = acc >> PRECISION_BITS;
                    out[(y * outW + x) * 3 + c] = (byte) (v < 0 ? 0 : v > 255 ? 255 : v);
                }
            }
        }
        return out;
    }

    private static double triangle(double x) {
        x = Math.abs(x);
        return x < 1.0 ? 1.0 - x : 0.0;
    }

    /** ImageNet's per-channel mean and standard deviation, which both vision models' processors normalise with. */
    static final float[] IMAGENET_MEAN = {0.485f, 0.456f, 0.406f}, IMAGENET_STD = {0.229f, 0.224f, 0.225f};

    /** As float CHW planes: each byte over 255, less {@code mean}, over {@code std}, per channel. */
    public float[] normalised(float[] mean, float[] std) {
        int n = width * height;
        float[] out = new float[n * 3];
        for (int i = 0; i < n; i++) {
            for (int c = 0; c < 3; c++) {
                out[c * n + i] = ((rgb[i * 3 + c] & 0xff) / 255f - mean[c]) / std[c];
            }
        }
        return out;
    }

    /** Decodes from a file, within {@code limits}. */
    public static Rgb read(java.nio.file.Path file, Limits limits) {
        try {
            long size = java.nio.file.Files.size(file);
            if (size > limits.maxBytes()) throw new Refused("the image is larger than allowed");
            return decode(java.nio.file.Files.readAllBytes(file), limits);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
