package org.liberationdata.fornax.sd;

import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Drawing an image from a prompt with a catalogue image set, as Fornax4j Server's {@code /v1/images/generations} and
 * fornax-api's in-process {@link org.liberationdata.fornax.api.ImageMaker} ({@link DiffusionProvider}) both do it: the
 * same files loaded, the same settings where a request leaves them out, the same seeds and the same PNG bytes, so an
 * image made in-process is the one a server sends for the same request.
 *
 * <p>Internal to Fornax's own modules (the server and this one's provider); it may change in any release.
 */
public final class ImageGeneration {
    private ImageGeneration() {}

    /** A catalogue image set's model: its diffusion model, VAE and text encoder ({@code llm}). */
    public static DiffusionModel load(Found f) {
        return new DiffusionModel(DiffusionModel.Config.builder().diffusionModel(f.file("diffusion_model").toString())
                .vae(f.file("vae").toString()).llm(f.file("llm").toString()).build());
    }

    /**
     * The engine's requests for {@code n} images of the prompt, the i-th with seed {@code seed + i}: steps and cfg null
     * take the set's own ({@link ModelCatalog#imageSteps}, {@link ModelCatalog#imageCfg}). Built before the model is
     * loaded, so a prompt the engine refuses fails first.
     *
     * @throws IllegalArgumentException for a prompt that names a file ({@code <image:PATH>}), which the engine would open
     */
    public static List<DiffusionModel.Request> requests(ModelSet set, String prompt, int width, int height, Integer steps,
                                                        Double cfg, long seed, int n) {
        double c = cfg != null ? cfg : ModelCatalog.imageCfg(set);
        int s = steps != null ? steps : ModelCatalog.imageSteps(set);
        List<DiffusionModel.Request> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(new DiffusionModel.Request(prompt, width, height, s, c, seed + i));
        return out;
    }

    /** A seed for a request that names none: a random one, of the size every engine takes. */
    public static long randomSeed() { return ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE); }

    /** The image as a PNG file's bytes: what a server's {@code b64_json} carries. */
    public static byte[] png(BufferedImage image) {
        var out = new ByteArrayOutputStream();
        try { ImageIO.write(image, "png", out); } catch (IOException e) { throw new UncheckedIOException(e); }
        return out.toByteArray();
    }
}
