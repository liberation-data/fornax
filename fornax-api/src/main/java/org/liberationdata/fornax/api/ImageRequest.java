package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * What to draw ({@link ImageMaker#generate(ImageRequest)}): a prompt, the size, how many images, and Fornax's own
 * settings that a Fornax4j Server's {@code /v1/images/generations} takes too. {@link #of} gives the server's defaults:
 * 1024x1024, one image, and the model's own steps and guidance (its catalogue entry's), with a random seed.
 *
 * <p>The values are checked when it is drawn, before anything is sent or loaded, as a server checks them, so the two
 * refuse a request alike: see {@link ImageMaker#generate(ImageRequest)}.
 *
 * @param n        how many images, each with the next seed: from 1 to 8 (OpenAI's {@code n})
 * @param steps    denoising steps, from 1 to 100, or null for the model's own (20, or 8 for a distilled Turbo)
 * @param cfgScale how closely the image follows the prompt (0 or more, finite), or null for the model's own
 * @param seed     the first image's seed (0 or more), or null for a random one; the same seed, size and settings give
 *                 the same image
 */
public record ImageRequest(String prompt, int width, int height, int n, Integer steps, Double cfgScale, Long seed) {
    public ImageRequest {
        Objects.requireNonNull(prompt, "prompt");
    }

    /** One 1024x1024 image of {@code prompt}, with the model's own steps and guidance and a random seed. */
    public static ImageRequest of(String prompt) { return new ImageRequest(prompt, 1024, 1024, 1, null, null, null); }

    /** In multiples of 16, from 64 to 4096 a side and at most 4 megapixels. */
    public ImageRequest withSize(int width, int height) {
        return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed);
    }

    public ImageRequest withN(int n) { return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed); }

    public ImageRequest withSteps(int steps) { return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed); }

    public ImageRequest withCfgScale(double cfgScale) {
        return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed);
    }

    public ImageRequest withSeed(long seed) { return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed); }
}
