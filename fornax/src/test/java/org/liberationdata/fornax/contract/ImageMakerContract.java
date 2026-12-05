package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.ImageMaker;
import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Speaker;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What an {@link ImageMaker} does wherever its model runs: {@link InProcessImageMakerIT} and
 * {@link RemoteImageMakerIT}. Tiny images in two steps, so that it runs on a CPU: what is checked is the shape of the
 * answer and its sameness, not the picture.
 */
abstract class ImageMakerContract {

    /** The Fornax the model runs through, opened once for the class. */
    abstract Fornax fornax();

    /** Which side this is, for {@link Sides#GIVEN}. */
    abstract String side();

    ImageMaker maker() { return fornax().imageMaker(Sides.IMAGE); }

    static final ImageRequest TINY = ImageRequest.of("a red fox in the snow").withSize(256, 256).withSteps(2).withSeed(42);

    private static final Map<Class<?>, Image> drawn = new ConcurrentHashMap<>();

    /** {@link #TINY}, drawn once per side: each image costs a minute or so on a CPU. */
    Image drawn() {
        return drawn.computeIfAbsent(getClass(), c -> {
            List<Image> images = maker().generate(TINY);
            assertEquals(1, images.size());
            return images.getFirst();
        });
    }

    @Test
    void drawsAPngOfTheSizeAsked() throws Exception {
        Image image = drawn();
        assertEquals(256, image.width());
        assertEquals(256, image.height());
        BufferedImage read = ImageIO.read(new ByteArrayInputStream(image.png()));
        assertNotNull(read, "not a PNG");
        assertEquals(256, read.getWidth());
        assertEquals(256, read.getHeight());
        int first = read.getRGB(0, 0);
        boolean varied = false;
        for (int y = 0; y < 256 && !varied; y += 8) for (int x = 0; x < 256 && !varied; x += 8) varied = read.getRGB(x, y) != first;
        assertTrue(varied, "an image of one colour");
    }

    /** The same request with the same seed gives the same PNG, asked for off the calling thread too. */
    @Test
    void anAsyncImageIsTheSyncOne() throws Exception {
        List<Image> again = maker().generateAsync(TINY).get(30, TimeUnit.MINUTES);
        assertEquals(1, again.size());
        assertArrayEquals(drawn().png(), again.getFirst().png());
    }

    /** In-process and on a server, the same request gives the same bytes: the second side to run checks. */
    @Test
    void drawsWhatTheOtherSideDraws() {
        Object other = Sides.GIVEN.putIfAbsent("image " + TINY, new Object[] {side(), drawn().png()});
        if (other instanceof Object[] o && !o[0].equals(side()))
            assertArrayEquals((byte[]) o[1], drawn().png(), "drawn " + o[0] + " and " + side());
    }

    @Test
    void refusesARequestItCantTake() {
        ImageMaker m = maker();
        assertEquals("prompt is required", assertThrows(IllegalArgumentException.class, () -> m.generate(" ")).getMessage());
        assertEquals("size must be from 64 to 4096 a side, in multiples of 16",
                assertThrows(IllegalArgumentException.class, () -> m.generate(TINY.withSize(250, 250))).getMessage());
        assertEquals("n can be at most 8", assertThrows(IllegalArgumentException.class, () -> m.generate(TINY.withN(9))).getMessage());
        assertThrows(IllegalArgumentException.class, () -> m.generateAsync(TINY.withSteps(0)));
        var file = assertThrows(IllegalArgumentException.class, () -> m.generate(ImageRequest.of("a fox <image:/etc/hosts>").withSize(256, 256)));
        assertTrue(file.getMessage().startsWith("prompt may not name a file"), file.getMessage());
    }

    @Test
    void isAnImageMakerAndNoMore() {
        Model m = fornax().open(Sides.IMAGE);
        assertTrue(m.is(ImageMaker.class));
        assertFalse(m.is(Chat.class));
        assertFalse(m.is(Speaker.class));
    }
}
