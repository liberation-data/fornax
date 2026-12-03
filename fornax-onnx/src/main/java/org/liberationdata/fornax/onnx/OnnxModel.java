package org.liberationdata.fornax.onnx;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.liberationdata.fornax.Isolation;
import org.liberationdata.fornax.MemoryCheck;
import org.liberationdata.fornax.Worker;

/**
 * An ONNX model, loaded from pinned files, run in this JVM or in an isolation {@link Worker}.
 *
 * <p>Both ways take and give the same things: {@link Tensor}s in, {@link Tensor}s out, {@link TensorSpec}s to
 * describe them. Nothing native crosses: in a worker, tensors go over the wire as their bytes, and the session lives
 * and dies there. An ONNX file is parsed by native code that has had its share of bugs, so a model from outside the
 * catalogue belongs in a worker (#42).
 *
 * <p>Every file is checked against its pinned sha256 before anything reads it further; then {@link OnnxScan} reads
 * the model, then ONNX Runtime. ONNX Runtime's library is the one {@code -Dfornax.onnxruntime.lib} names (the natives
 * jars come later).
 */
public final class OnnxModel implements AutoCloseable {

    /**
     * One file, pinned by its sha256 in lower-case hex. Any other spelling is refused here: it would never match, and
     * the file would be refused as if it had changed.
     */
    public record Pinned(Path path, String sha256) {
        public Pinned {
            if (!sha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("not a sha256 in lower-case hex");
        }
    }

    /** A model file, and the files it keeps tensor data in, each pinned. */
    public record Source(Pinned model, List<Pinned> siblings) {
        public Source {
            siblings = List.copyOf(siblings);
        }

        public Source(Pinned model) {
            this(model, List.of());
        }

        List<Path> files() {
            var files = new ArrayList<Path>();
            files.add(model.path());
            siblings.forEach(s -> files.add(s.path()));
            return files;
        }
    }

    private static final System.Logger LOG = System.getLogger(OnnxModel.class.getName());

    private final Source source;
    private final OrtSession.Options options;
    private final List<TensorSpec> inputs, outputs;
    private final long expectedBytes;
    private final OrtSession session;      // in process
    private final Worker worker;           // isolated
    private Worker.Instance instance;

    private OnnxModel(Source source, OrtSession.Options options, OrtSession session, Worker worker,
                      Worker.Instance instance, List<TensorSpec> inputs, List<TensorSpec> outputs, long expectedBytes) {
        this.source = source;
        this.options = options;
        this.session = session;
        this.worker = worker;
        this.instance = instance;
        this.inputs = inputs;
        this.outputs = outputs;
        this.expectedBytes = expectedBytes;
    }

    /** Opens the model where {@link Isolation#configured()} says, logging the memory check's notices. */
    public static OnnxModel open(Source source, OrtSession.Options options) {
        return open(source, options, Isolation.configured(),
                notice -> LOG.log(System.Logger.Level.WARNING, notice));
    }

    /**
     * Opens the model, in this JVM or in a worker of its own.
     *
     * @param notice the memory check's notice, if the model may not fit
     * @throws ModelRefused   if a file doesn't match its pin, or the scan refuses the model
     * @throws RuntimeFailure if ONNX Runtime can't load it
     */
    public static OnnxModel open(Source source, OrtSession.Options options, Isolation isolation, Consumer<String> notice) {
        MemoryCheck.files(Ort.LIBRARY, source.model().path().getFileName().toString(), source.files(), notice);
        if (isolation == Isolation.PROCESS) {
            var worker = new Worker("onnx", Worker.Options.DEFAULT);
            try {
                var instance = worker.open(OnnxService.class.getName(), OnnxService.config(source, options));
                var info = new org.liberationdata.fornax.Wire.In(instance.invoke("info", new byte[0]));
                var in = OnnxService.decodeSpecs(info);
                var out = OnnxService.decodeSpecs(info);
                return new OnnxModel(source, options, null, worker, instance, in, out, info.longValue());
            } catch (RuntimeException | Error e) {
                worker.close();
                throw e;
            }
        }
        var session = load(source, options);
        return new OnnxModel(source, options, session, null, null, session.inputs(), session.outputs(),
                session.expectedBytes());
    }

    /** Reads, checks and loads the files in this JVM: in process, and in the worker. */
    static OrtSession load(Source source, OrtSession.Options options) {
        byte[] model = pinned(source.model());
        var siblings = new LinkedHashMap<String, byte[]>();
        for (var s : source.siblings()) siblings.put(s.path().getFileName().toString(), pinned(s));
        return OrtSession.open(Ort.shared(), model, siblings, options);
    }

    private static byte[] pinned(Pinned p) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(p.path());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            String got = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!got.equals(p.sha256())) throw new ModelRefused("a model file doesn't match its pinned sha256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return bytes;
    }

    public List<TensorSpec> inputs() {
        return inputs;
    }

    public List<TensorSpec> outputs() {
        return outputs;
    }

    /** The memory the model is expected to take: its files' bytes, the runtime's working memory not counted. */
    public long expectedBytes() {
        return expectedBytes;
    }

    /** Whether it runs in a worker. */
    public boolean isolated() {
        return worker != null;
    }

    /**
     * Runs the model; its outputs are copied into {@code results}. In a worker, a broken session ({@link SessionBroken})
     * is replaced: the worker's instance is closed, and the next run opens the model again there.
     *
     * @throws RuntimeFailure if the runtime refuses this run but the session goes on; from a worker its code is -1
     * @throws SessionBroken  if the run broke the session; in process, close the model and open it again
     */
    public synchronized Map<String, Tensor> run(Map<String, Tensor> in, Arena results) {
        if (session != null) return session.run(in, results);
        if (instance == null) instance = worker.open(OnnxService.class.getName(), OnnxService.config(source, options));
        try {
            return OnnxService.decodeTensors(instance.invoke("run", OnnxService.encodeTensors(in)), results);
        } catch (SessionBroken e) {
            instance.close();
            instance = null;
            throw e;
        }
    }

    @Override
    public synchronized void close() {
        if (session != null) session.close();
        if (instance != null) instance.close();
        if (worker != null) worker.close();
    }
}
