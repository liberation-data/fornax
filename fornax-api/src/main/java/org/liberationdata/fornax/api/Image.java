package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * An image an {@link ImageMaker} drew: a PNG file's bytes, and its size in pixels. PNG rather than a
 * {@code java.awt.image.BufferedImage}, so fornax-api needs no {@code java.desktop}, and because a PNG is what a Fornax4j
 * Server sends: in-process and remote images are the same bytes. Write it to a file as it is, or read it with
 * {@code ImageIO.read(new ByteArrayInputStream(png))}.
 */
public record Image(byte[] png, int width, int height) {
    public Image {
        Objects.requireNonNull(png, "png");
        if (width <= 0 || height <= 0)
            throw new IllegalArgumentException("an image is at least 1x1, not " + width + "x" + height);
    }
}
