package org.liberationdata.fornax.sd;

import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.ImageMaker;
import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * fornax-api's images in-process, through stable-diffusion.cpp: with fornax-sd on the classpath, {@code Fornax.open()}
 * runs a catalogue image set ({@code flux2-klein}, {@code z-image-turbo}, ...) as an {@link ImageMaker}. Sets load, and
 * requests are drawn, as Fornax4j Server does it ({@link ImageGeneration}), so the two give the same PNGs; a set that
 * edits an image (Qwen-Image-Edit) has no {@link Capability#IMAGE} trait here or there ({@link InProcessProvider} has the
 * rest: names, downloads, the pool, closing).
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}; use it through {@code Fornax}.
 */
public final class DiffusionProvider extends InProcessProvider {

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new DiffusionProvider(shared, FornaxHub.standard());
        }
    }

    DiffusionProvider(Shared shared, FornaxHub hub) {
        super(shared, EnumSet.of(Capability.IMAGE), Map.of(), hub);
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    @Override protected AutoCloseable load(Found f) { return ImageGeneration.load(f); }

    @Override protected void stop(AutoCloseable model) { ((DiffusionModel) model).cancel(); }

    /**
     * The engine's requests for a request checked as a server checks it ({@link Requests#image}), with the set's own
     * steps and guidance where it leaves them out and a random seed where it names none, as a server picks one.
     */
    static List<DiffusionModel.Request> requests(String id, ImageRequest r) {
        Requests.image(r);
        long seed = r.seed() != null ? r.seed() : ImageGeneration.randomSeed();
        return ImageGeneration.requests(ModelCatalog.require(id), r.prompt(), r.width(), r.height(), r.steps(), r.cfgScale(),
                seed, r.n());
    }

    private static List<Image> images(List<BufferedImage> drawn) {
        List<Image> out = new ArrayList<>();
        for (BufferedImage b : drawn) out.add(new Image(ImageGeneration.png(b), b.getWidth(), b.getHeight()));
        return out;
    }

    /** A catalogue image set as an {@link ImageMaker}: its traits say whether it may be used as one. */
    final class Handle extends InProcessProvider.Handle implements ImageMaker {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public List<Image> generate(ImageRequest request) {
            need(Capability.IMAGE);
            List<DiffusionModel.Request> requests = requests(id(), request);
            return call(id(), Capability.IMAGE, (DiffusionModel m) -> {
                List<Image> out = new ArrayList<>();
                for (var r : requests) {
                    checkOpen();   // closed between images: close() stopped only the one under way
                    out.addAll(images(m.generate(r)));
                }
                return out;
            });
        }

        /**
         * Each image is the engine's own future, which cancelling the returned one cancels: the run stops at its next
         * step, or never starts if it is still waiting for the model's thread; the images not yet begun aren't.
         */
        @Override public CompletableFuture<List<Image>> generateAsync(ImageRequest request) {
            need(Capability.IMAGE);
            List<DiffusionModel.Request> requests = requests(id(), request);
            return callAsync(id(), Capability.IMAGE, (DiffusionModel m, CompletableFuture<List<Image>> out) -> {
                List<Image> images = new ArrayList<>();
                for (var r : requests) {
                    if (out.isDone()) throw new CancellationException("cancelled");
                    checkOpen();   // closed between images: close() stopped only the one under way
                    CompletableFuture<List<BufferedImage>> engine = m.generateAsync(r);
                    out.whenComplete((x, e) -> { if (out.isCancelled()) engine.cancel(true); });
                    try { images.addAll(images(engine.join())); }
                    catch (CompletionException e) {
                        if (e.getCause() instanceof RuntimeException re) throw re;
                        throw e;
                    }
                }
                return images;
            });
        }
    }
}
