package org.liberationdata.fornax.api;

import org.liberationdata.fornax.api.internal.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

/**
 * A Fornax4j Server, through its OpenAI-compatible routes: the remote side of each capability interface. Its errors
 * become the local side's exceptions: a 400 or 404 is {@link IllegalArgumentException}, anything else
 * {@link IllegalStateException}, and a server that can't be reached {@link UncheckedIOException}. Once the
 * {@link Fornax} is closed, its models' calls are {@link IllegalStateException}.
 */
final class RemoteServer {

    private final URI base;   // ends in /v1
    private final String apiKey;
    private final HttpClient http;
    private volatile boolean closed;

    RemoteServer(URI server, String apiKey) {
        String s = server.toString().replaceAll("/+$", "");
        this.base = URI.create(s.endsWith("/v1") ? s : s + "/v1");
        this.apiKey = apiKey;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    URI base() { return base; }

    /** For {@link Fornax#close}: its models refuse calls from now on, and calls under way are cut off. */
    void close() {
        closed = true;
        http.shutdownNow();
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("this Fornax is closed");
    }

    /** The model by this name on the server, its traits asked for now: a name it doesn't have fails here. */
    Model open(String id) {
        Map<String, Object> m = Json.map(json(get("models/" + URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20"))));
        return new RemoteModel(id, traits(m));
    }

    List<ModelInfo> models() {
        List<ModelInfo> out = new ArrayList<>();
        List<Object> data = Json.list(Json.map(json(get("models"))).get("data"));
        if (data != null) for (Object o : data) {
            Map<String, Object> m = Json.map(o);
            if (m != null && m.get("id") instanceof String id) out.add(new ModelInfo(id, traits(m)));
        }
        return out;
    }

    private static Set<Capability> traits(Map<String, Object> model) {
        Set<Capability> out = EnumSet.noneOf(Capability.class);
        List<Object> caps = model == null ? null : Json.list(model.get("capabilities"));
        if (caps != null) for (Object c : caps) {
            Capability t = c instanceof String s ? Capability.fromWire(s) : null;
            if (t != null) out.add(t);
        }
        return out;
    }

    // ---- requests ----

    private HttpRequest.Builder request(String path) {
        var b = HttpRequest.newBuilder(URI.create(base + "/" + path)).timeout(Duration.ofHours(1));
        if (apiKey != null) b.header("Authorization", "Bearer " + apiKey);
        return b;
    }

    private HttpRequest get(String path) { return request(path).GET().build(); }

    private HttpRequest post(String path, Object body) {
        return request(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build();
    }

    /** The reply's JSON, or the exception its error status stands for. */
    private Object json(HttpRequest req) {
        checkOpen();
        HttpResponse<String> res;
        try { res = http.send(req, HttpResponse.BodyHandlers.ofString()); }
        catch (IOException e) { throw unreachable(e); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("interrupted while waiting for " + base);
        }
        return reply(res);
    }

    /**
     * {@code read} of the reply's JSON, off the calling thread. A future of its own: cancelling the client's aborts the
     * exchange (the server takes that as a stop) but at times completes it, and its dependents, with "Request
     * cancelled" rather than as cancelled. Cancelling this one leaves it cancelled, then aborts the exchange.
     */
    private <T> CompletableFuture<T> jsonAsync(HttpRequest req, Function<Object, T> read) {
        checkOpen();
        var out = new CompletableFuture<T>();
        var sent = http.sendAsync(req, HttpResponse.BodyHandlers.ofString());
        sent.whenComplete((res, e) -> {
            Throwable c = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
            if (c != null) out.completeExceptionally(c instanceof IOException io ? unreachable(io) : c);
            else try { out.complete(read.apply(reply(res))); }
            catch (RuntimeException x) { out.completeExceptionally(x); }
        });
        out.whenComplete((r, e) -> { if (e instanceof CancellationException) sent.cancel(true); });
        return out;
    }

    private RuntimeException unreachable(IOException e) {
        if (closed) return new IllegalStateException("this Fornax is closed", e);
        String what = e instanceof ConnectException ? "can't connect to " : "lost the connection to ";
        return new UncheckedIOException(what + base + (e.getMessage() == null ? "" : ": " + e.getMessage()), e);
    }

    private Object reply(HttpResponse<String> res) {
        int status = res.statusCode();
        if (status / 100 == 2) {
            try { return Json.parse(res.body()); }
            catch (IllegalArgumentException e) { throw new IllegalStateException(base + " answered with something that isn't JSON: " + e.getMessage()); }
        }
        String message = "HTTP " + status;
        try {
            Map<String, Object> error = Json.map(Json.map(Json.parse(res.body())).get("error"));
            if (error != null && error.get("message") instanceof String m) message = m;
        } catch (RuntimeException notJson) { /* the status says it */ }
        if (status == 400 || status == 404) throw new IllegalArgumentException(message);
        if (status == 401 || status == 403) throw new IllegalStateException(base + " refused the request (" + message + "): check its key "
                + "(fornax.api.key for fornax.server, fornax.model.<id>.api.key for a model's own server)");
        throw new IllegalStateException(base + ": " + message);
    }

    // ---- the capabilities ----

    final class RemoteModel implements Chat, Embedder, Transcriber {
        private final String id;
        private final Set<Capability> traits;

        RemoteModel(String id, Set<Capability> traits) {
            this.id = id;
            this.traits = Set.copyOf(traits);
        }

        @Override public String id() { return id; }

        @Override public Set<Capability> capabilities() { return traits; }

        /** For a call on a handle cast rather than given by {@link #as}: it implements every interface. */
        private void need(Capability c) {
            if (!traits.contains(c)) throw new UnsupportedCapabilityException(id, c, traits);
        }

        @Override public Reply chat(List<Message> messages) {
            need(Capability.CHAT);
            return reply(json(post("chat/completions", chatBody(messages))));
        }

        @Override public CompletableFuture<Reply> chatAsync(List<Message> messages) {
            need(Capability.CHAT);
            return jsonAsync(post("chat/completions", chatBody(messages)), RemoteModel::reply);
        }

        private Map<String, Object> chatBody(List<Message> messages) {
            if (messages.isEmpty()) throw new IllegalArgumentException("messages can't be empty");
            List<Object> ms = new ArrayList<>();
            for (Message m : messages) ms.add(Map.of("role", m.role(), "content", m.content()));
            return Map.of("model", id, "messages", ms);
        }

        private static Reply reply(Object json) {
            Map<String, Object> r = Json.map(json);
            Map<String, Object> choice = Json.map(Json.list(r.get("choices")).getFirst());
            Map<String, Object> message = Json.map(choice.get("message"));
            Map<String, Object> usage = Json.map(r.get("usage"));
            return new Reply(message.get("content") instanceof String s ? s : "",
                    choice.get("finish_reason") instanceof String f ? f : null,
                    usage == null ? 0 : whole(usage.get("prompt_tokens")), usage == null ? 0 : whole(usage.get("completion_tokens")));
        }

        @Override public Embeddings embed(List<String> texts) {
            need(Capability.EMBEDDING);
            if (texts.isEmpty()) throw new IllegalArgumentException("texts can't be empty");
            Map<String, Object> r = Json.map(json(post("embeddings", Map.of("model", id, "input", List.copyOf(texts)))));
            List<Object> data = Json.list(r.get("data"));
            float[][] vectors = new float[texts.size()][];
            for (Object o : data) {
                Map<String, Object> d = Json.map(o);
                List<Object> e = Json.list(d.get("embedding"));
                float[] v = new float[e.size()];
                for (int i = 0; i < v.length; i++) v[i] = ((Number) e.get(i)).floatValue();
                vectors[whole(d.get("index"))] = v;
            }
            Map<String, Object> usage = Json.map(r.get("usage"));
            return new Embeddings(vectors, usage == null ? 0 : whole(usage.get("prompt_tokens")));
        }

        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            need(Capability.TRANSCRIPTION);
            if (samples.length == 0) throw new IllegalArgumentException("samples can't be empty");
            if (sampleRate <= 0) throw new IllegalArgumentException("sampleRate must be positive, not " + sampleRate);
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("model", id);
            fields.put("response_format", "verbose_json");
            if (language != null) fields.put("language", language);
            String boundary = "fornax" + HexFormat.of().formatHex(randomBytes());
            var req = request("audio/transcriptions").header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(multipart(boundary, fields, wav(samples, sampleRate)))).build();
            Map<String, Object> r = Json.map(json(req));
            return new Transcription(r.get("text") instanceof String t ? t.strip() : "",
                    r.get("language") instanceof String l ? languageCode(l) : null);
        }
    }

    /**
     * The code ({@code en}) for a language's name as a server's {@code verbose_json} gives it ({@code english}), so a
     * transcription says the same on a server as in-process; a name it doesn't know (or a code) is given as it is.
     */
    static String languageCode(String name) {
        String code = LANGUAGE_CODES.get(name.toLowerCase(Locale.ROOT));
        return code != null ? code : name;
    }

    /** The server's names (FornaxServer.languageName): Java's in English, except where whisper's differ. */
    private static final Map<String, String> LANGUAGE_CODES = languageCodes();

    private static Map<String, String> languageCodes() {
        Map<String, String> codes = new LinkedHashMap<>();
        for (String c : Locale.getISOLanguages())   // getLanguage(): the current code for an old one Java lists too (ji, iw, in)
            codes.putIfAbsent(Locale.of(c).getDisplayLanguage(Locale.ENGLISH).toLowerCase(Locale.ROOT), Locale.of(c).getLanguage());
        codes.putAll(Map.of("bengali", "bn", "javanese", "jw", "maori", "mi", "myanmar", "my", "nynorsk", "nn",
                "hawaiian", "haw", "cantonese", "yue"));
        return Map.copyOf(codes);
    }

    private static int whole(Object n) { return n instanceof Number x ? x.intValue() : 0; }

    private static byte[] randomBytes() {
        byte[] b = new byte[12];
        ThreadLocalRandom.current().nextBytes(b);
        return b;
    }

    private static byte[] multipart(String boundary, Map<String, String> fields, byte[] wav) {
        var out = new ByteArrayOutputStream();
        for (var f : fields.entrySet()) {
            out.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f.getKey() + "\"\r\n\r\n"
                    + f.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        out.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.writeBytes(wav);
        out.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    /** Mono 16-bit PCM: what every WAV reader takes, at a quarter of float's size and well past whisper's needs. */
    static byte[] wav(float[] samples, int sampleRate) {
        int data = samples.length * 2;
        ByteBuffer b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + data).put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(sampleRate).putInt(sampleRate * 2).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(data);
        for (float s : samples) b.putShort((short) Math.round(Math.max(-1f, Math.min(1f, s)) * 32767));
        return b.array();
    }
}
