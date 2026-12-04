package org.liberationdata.fornax.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.BitSet;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/** The vision adapters' parts that need no model: boxes, NMS, masks and their areas, images and their limits. */
class VisionTest {

    @Test
    void boxOverlap() {
        var a = new Box(0, 0, 10, 10);
        assertEquals(1f, a.iou(a), 1e-6);
        assertEquals(25f / 175f, a.iou(new Box(5, 5, 15, 15)), 1e-6);
        assertEquals(0f, a.iou(new Box(10, 0, 20, 10)));     // touching isn't overlapping
        assertEquals(new Box(0, 0, 5, 5), new Box(-3, -1, 7, 9).clip(5, 5));
        assertThrows(IllegalArgumentException.class, () -> new Box(5, 0, 1, 1));
    }

    @Test
    void nmsKeepsTheBestOfEachOverlappingGroupPerLabel() {
        var found = List.of(
                new Detection("pool", 0.6f, new Box(0, 0, 10, 10)),
                new Detection("pool", 0.9f, new Box(1, 1, 11, 11)),     // overlaps the first: it wins
                new Detection("tree", 0.5f, new Box(1, 1, 11, 11)),     // another label: kept
                new Detection("pool", 0.4f, new Box(50, 50, 60, 60)));  // apart: kept
        var kept = GroundingDino.nms(found, GroundingDino.Options.defaults());
        assertEquals(List.of(found.get(1), found.get(2), found.get(3)), kept);
        assertEquals(1, GroundingDino.nms(found, new GroundingDino.Options(0.3f, 0.5f, 1)).size());
    }

    @Test
    void crossLabelSuppressionIsOffByDefaultAndKeepsTheBestWhenOn() {
        var roof = new Detection("roof", 0.43f, new Box(0, 0, 100, 100));
        var shed = new Detection("shed", 0.30f, new Box(2, 2, 100, 100));      // the same roof, as a shed
        var tree = new Detection("tree", 0.40f, new Box(150, 150, 200, 200));  // apart
        var found = List.of(shed, roof, tree);
        assertEquals(List.of(roof, tree, shed), GroundingDino.nms(found, GroundingDino.Options.defaults()));
        assertEquals(List.of(roof, tree), GroundingDino.nms(found, GroundingDino.Options.defaults().withCrossLabelIou(0.7f)));
    }

    @Test
    void optionsTheirDefaultsAndPerLabelThresholds() {
        var d = GroundingDino.Options.defaults();
        assertEquals(1f, d.maxBoxShare());
        assertEquals(java.util.Map.of(), d.labelThresholds());
        var o = d.withLabelThreshold(" Trampoline ", 0.45f).withMaxBoxShare(0.6f);
        assertEquals(0.45f, o.threshold("trampoline"));
        assertEquals(0.45f, o.threshold("TRAMPOLINE"));
        assertEquals(0.3f, o.threshold("tree"));
        assertEquals(0.6f, o.maxBoxShare());
        assertThrows(IllegalArgumentException.class, () -> d.withMaxBoxShare(0));
        assertThrows(IllegalArgumentException.class, () -> d.withMaxBoxShare(1.5f));
    }

    static Mask rect(int w, int h, int x0, int y0, int x1, int y1) {
        var b = new BitSet(w * h);
        for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) b.set(y * w + x);
        return new Mask(w, h, b);
    }

    @Test
    void maskAreasAndCover() {
        var roof = rect(100, 100, 10, 10, 50, 50);             // 1600 px
        var tree = rect(100, 100, 40, 40, 70, 70);             // covers 10 x 10 of the roof
        assertEquals(1600, roof.count());
        assertEquals(16.0, roof.squareMetres(0.1), 1e-9);      // 1600 px at 10 cm
        assertEquals(100.0 / 1600, roof.shareCoveredBy(tree), 1e-12);
        assertEquals(1600 + 900 - 100, roof.or(tree).count());
        assertEquals(new Box(10, 10, 50, 50), roof.bounds());
        assertNull(new Mask(4, 4, new BitSet()).bounds());
        assertEquals(0.0, new Mask(4, 4, new BitSet()).shareCoveredBy(roof.and(roof)), 0);
        assertThrows(IllegalArgumentException.class, () -> roof.and(rect(10, 10, 0, 0, 1, 1)));
    }

    @Test
    void aMaskIsACopy() {
        var bits = new BitSet();
        bits.set(0);
        var m = new Mask(2, 2, bits);
        bits.set(1);
        assertEquals(1, m.count());
    }

    static byte[] png(int w, int h) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    @Test
    void imagesOverTheLimitsAreRefusedBeforeDecoding() throws Exception {
        byte[] small = png(40, 30);
        var rgb = Rgb.decode(small, Rgb.Limits.standard());
        assertEquals(40, rgb.width());
        assertEquals(30, rgb.height());
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(small, new Rgb.Limits(10, 8192, 1_000_000)));
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(small, new Rgb.Limits(1 << 20, 39, 1_000_000)));
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(small, new Rgb.Limits(1 << 20, 8192, 1199)));
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(new byte[] {1, 2, 3}, Rgb.Limits.standard()));
    }

    /** A PNG whose header claims 100000 x 100000 pixels is refused from its header, before memory is taken for it. */
    @Test
    void aHeaderThatClaimsAHugeImageIsRefused() throws Exception {
        byte[] p = png(1, 1);
        // IHDR's width and height are at bytes 16..23; its CRC would no longer match, but the size is read first
        java.nio.ByteBuffer.wrap(p).putInt(16, 100_000).putInt(20, 100_000);
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(p, Rgb.Limits.standard()));
    }

    @Test
    void resizeKeepsAFlatImageFlatAndNormalisesPerChannel() {
        byte[] px = new byte[6 * 4 * 3];
        for (int i = 0; i < px.length; i += 3) {
            px[i] = (byte) 255;
            px[i + 1] = (byte) 128;
            px[i + 2] = 0;
        }
        var r = new Rgb(6, 4, px).resize(13, 7);
        for (int i = 0; i < r.rgb().length; i += 3) {
            assertEquals(255, r.rgb()[i] & 0xff);
            assertEquals(128, r.rgb()[i + 1] & 0xff);
            assertEquals(0, r.rgb()[i + 2] & 0xff);
        }
        float[] n = new Rgb(1, 1, new byte[] {(byte) 255, 0, 51}).normalised(new float[] {0.5f, 0, 0.1f}, new float[] {0.5f, 1, 0.5f});
        assertArrayEquals(new float[] {1f, 0f, 0.2f}, n, 1e-6f);
    }

    @Test
    void samsUpsamplingIsTorchsBilinear() {
        // 2x2 -> 4x4, align_corners=False: the corners stay, the middle interpolates by quarters
        float[] out = Sam2.bilinear(new float[] {0, 4, 8, 12}, 2, 2, 4, 4);
        assertArrayEquals(new float[] {0, 1, 3, 4, 2, 3, 5, 6, 6, 7, 9, 10, 8, 9, 11, 12}, out, 1e-6f);
        assertArrayEquals(new float[] {6}, Sam2.bilinear(new float[] {0, 4, 8, 12}, 2, 2, 1, 1), 1e-6f);
    }
}
