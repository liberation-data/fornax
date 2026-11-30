package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class KeyframeTest {
    private static BufferedImage of(int w, int h, java.util.function.IntBinaryOperator rgb) {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, rgb.applyAsInt(x, y));
        return img;
    }

    private static int grey(BufferedImage img, int x, int y) { return img.getRGB(x, y) & 255; }

    @Test void aPictureOfItsOwnSizeIsLeftAsItIs() {
        var img = of(96, 64, (x, y) -> x * 2 << 16 | y * 3 << 8 | x + y);
        var out = Keyframe.cover(img, 96, 64);
        for (int y = 0; y < 64; y++) for (int x = 0; x < 96; x++) assertEquals(img.getRGB(x, y), out.getRGB(x, y), x + "," + y);
    }

    @Test void theCentreIsKept() {
        // a red band top and bottom, a sixth of the height each, which 3:2 cuts off a square
        var img = of(1024, 1024, (x, y) -> y < 160 || y >= 864 ? 0xFF0000 : 0x00FF00);
        var out = Keyframe.cover(img, 672, 448);
        assertEquals(672, out.getWidth());
        assertEquals(448, out.getHeight());
        for (int y : new int[]{0, 224, 447}) assertEquals(0x00FF00, out.getRGB(300, y) & 0xFFFFFF, "row " + y);
        // and the sides of a wide one
        var wide = of(1000, 500, (x, y) -> x < 240 || x >= 760 ? 0xFF0000 : 0x00FF00);
        var sq = Keyframe.cover(wide, 512, 512);
        for (int x : new int[]{0, 256, 511}) assertEquals(0x00FF00, sq.getRGB(x, 200) & 0xFFFFFF, "column " + x);
    }

    @Test void aFinePatternDoesNotAlias() {
        // one-pixel checks have no detail that 672 places can show: they come out grey, where nearest neighbour gives black and white
        var out = Keyframe.cover(of(1024, 683, (x, y) -> (x + y) % 2 == 0 ? 0xFFFFFF : 0), 672, 448);
        for (int y = 10; y < 438; y += 7) for (int x = 10; x < 662; x += 7) assertEquals(127.5, grey(out, x, y), 12, x + "," + y);
    }

    @Test void aFlatPictureStaysFlatToItsEdges() {
        for (int[] s : new int[][]{{100, 70}, {1000, 700}, {673, 449}}) {
            var out = Keyframe.cover(of(s[0], s[1], (x, y) -> 0x406080), 672, 448);
            for (int x : new int[]{0, 1, 335, 671}) for (int y : new int[]{0, 1, 447}) assertEquals(0x406080, out.getRGB(x, y) & 0xFFFFFF);
        }
    }

    @Test void anEdgeDoesNotWrapPastBlackAndWhite() {
        var out = Keyframe.cover(of(400, 300, (x, y) -> x < 200 ? 0 : 0xFFFFFF), 600, 450);
        assertEquals(0, grey(out, 10, 10));
        assertEquals(255, grey(out, 590, 10));
        for (int x = 290; x < 310; x++) assertTrue(x < 298 ? grey(out, x, 50) < 60 : x < 302 || grey(out, x, 50) > 195, x + ": " + grey(out, x, 50));
    }

    @Test void whatIsTransparentIsWhite() {
        var img = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
        assertEquals(0xFFFFFF, Keyframe.cover(img, 64, 64).getRGB(30, 30) & 0xFFFFFF);
        for (int y = 0; y < 128; y++) for (int x = 0; x < 128; x++) img.setRGB(x, y, 0x80000000);
        assertEquals(127, grey(Keyframe.cover(img, 64, 64), 30, 30), 1);
    }

    @Test void aPictureTooSmallOrTooLongIsRefused() {
        var small = assertThrows(IllegalArgumentException.class, () -> Keyframe.cover(of(200, 63, (x, y) -> 0), 672, 448));
        assertTrue(small.getMessage().contains("too small"), small.getMessage());
        var tall = assertThrows(IllegalArgumentException.class, () -> Keyframe.cover(of(100, 241, (x, y) -> 0), 672, 448));
        assertTrue(tall.getMessage().contains("too long"), tall.getMessage());
        assertEquals(448, Keyframe.cover(of(100, 240, (x, y) -> 0), 672, 448).getHeight());
        assertEquals(448, Keyframe.cover(of(64, 64, (x, y) -> 0), 672, 448).getHeight());
    }

    /** A 2x3 picture whose corners differ, turned each way and back. */
    @Test void everyOrientationIsPutUpright() {
        int[] a = {0x010000, 0x020000, 0x030000, 0x040000, 0x050000, 0x060000};
        var want = of(2, 3, (x, y) -> a[y * 2 + x]);
        java.util.function.IntFunction<BufferedImage> stored = o -> o < 5
                ? of(2, 3, (x, y) -> a[(o == 3 || o == 4 ? 2 - y : y) * 2 + (o == 2 || o == 3 ? 1 - x : x)])
                : of(3, 2, (x, y) -> a[switch (o) {
                    case 5 -> x * 2 + y;              // transposed
                    case 6 -> x * 2 + (1 - y);        // needs a quarter turn clockwise
                    case 7 -> (2 - x) * 2 + (1 - y);  // transverse
                    default -> (2 - x) * 2 + y;       // needs a quarter turn back
                }]);
        for (int o = 1; o <= 8; o++) {
            var got = Keyframe.upright(stored.apply(o), o);
            assertEquals(2, got.getWidth(), "orientation " + o);
            for (int y = 0; y < 3; y++) for (int x = 0; x < 2; x++)
                assertEquals(want.getRGB(x, y), got.getRGB(x, y), "orientation " + o + " at " + x + "," + y);
        }
    }

    private static byte[] jpeg(boolean le, int orientation, int... ifdOffset) {
        var b = new ByteArrayOutputStream();
        b.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 4, 1, 2});   // another segment first
        b.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xE1, 0, 2 + 6 + 8 + 2 + 12, 'E', 'x', 'i', 'f', 0, 0});
        int off = ifdOffset.length > 0 ? ifdOffset[0] : 8;
        b.writeBytes(le ? new byte[]{'I', 'I', 42, 0, (byte) off, 0, 0, (byte) (off >> 24), 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, (byte) orientation, 0, 0, 0}
                : new byte[]{'M', 'M', 0, 42, 0, 0, 0, (byte) off, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, (byte) orientation, 0, 0});
        return b.toByteArray();
    }

    @Test void theOrientationIsReadInEitherByteOrder() {
        for (int o = 1; o <= 8; o++) {
            assertEquals(o, Keyframe.orientation(jpeg(true, o)));
            assertEquals(o, Keyframe.orientation(jpeg(false, o)));
        }
        assertEquals(1, Keyframe.orientation(jpeg(true, 9)));
        assertEquals(1, Keyframe.orientation(new byte[0]));
        assertEquals(1, Keyframe.orientation(new byte[]{(byte) 0x89, 'P', 'N', 'G'}));
        assertEquals(1, Keyframe.orientation(jpeg(true, 6, 0x7F000010)), "an offset past the end");
        assertEquals(1, Keyframe.orientation(jpeg(true, 6, 0xF0000010)), "an offset past 2 GB");
    }

    /** Cut anywhere, or any byte of it changed, it is an orientation or 1, and never an exception. */
    @Test void aDamagedHeaderIsNoOrientation() {
        byte[] whole = jpeg(false, 6);
        for (int n = 0; n < whole.length; n++) assertTrue(Keyframe.orientation(java.util.Arrays.copyOf(whole, n)) >= 1);
        for (int i = 0; i < whole.length; i++) for (int v : new int[]{0, 1, 127, 128, 255}) {
            byte[] b = whole.clone();
            b[i] = (byte) v;
            int o = Keyframe.orientation(b);
            assertTrue(o >= 1 && o <= 8);
        }
    }
}
