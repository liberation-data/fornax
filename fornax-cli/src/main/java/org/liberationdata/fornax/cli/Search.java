package org.liberationdata.fornax.cli;

import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.cli.Args.UsageException;
import org.liberationdata.fornax.hub.HubException;
import org.liberationdata.fornax.hub.HubException.Reason;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.RepoIndex;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * {@code fornax search}: the catalogue's models, then the Hub's public GGUF repos, for some words. The search is public,
 * so it sends no token and follows no redirect, and its answer is bounded in size and time. What the Hub returns was
 * written by strangers: a repo whose id isn't one isn't shown, and other text is printed without control characters.
 */
final class Search {
    static final Set<String> OPTIONS = Set.of();

    static final String USAGE = """
            usage: fornax search <words>

              fornax search qwen coder

            Shows the catalogue's models that match, then up to 20 public GGUF repos on Hugging Face, where the words
            are sent (without your token). Nobody at Fornax has checked those repos, and some won't load: the license
            is what the repo's owner wrote. fornax pull <org/name> lists a repo's files and their sizes.
            With HF_HUB_OFFLINE=1, only the catalogue is searched.""";

    /** A repo the Hub found. {@code license} is null when its owner gave none. */
    record Hit(String repo, String license, boolean gated) {}

    static final int LIMIT = 20, MAX_WORDS = 200, MAX_BODY = 1 << 20;
    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,95}/[A-Za-z0-9][A-Za-z0-9._-]{0,95}");

    /** The environment as a map, for the tests. */
    static Search from(Map<String, String> env, URI endpoint, PrintStream out) {
        String off = env.get("HF_HUB_OFFLINE");   // as RepoIndex reads it
        boolean offline = off != null && Set.of("1", "true", "yes", "on").contains(off.trim().toLowerCase(Locale.ROOT));
        return new Search(endpoint, offline, Duration.ofSeconds(30), out);
    }

    private final URI endpoint;
    private final boolean offline;
    private final Duration timeout;
    private final PrintStream out;

    Search(URI endpoint, boolean offline, Duration timeout, PrintStream out) {
        this.endpoint = endpoint;
        this.offline = offline;
        this.timeout = timeout;
        this.out = out;
    }

    static Search standard(PrintStream out) {
        return from(System.getenv(), RepoIndex.endpoint(), out);
    }

    int run(Args a) throws IOException {
        String words = String.join(" ", a.positional()).strip();
        if (words.isEmpty()) throw new UsageException("search for what? Give some words");
        if (words.length() > MAX_WORDS) throw new UsageException("at most " + MAX_WORDS + " characters");
        List<ModelSet> known = catalogue(words);
        if (!known.isEmpty()) {
            out.println("In Fornax's catalogue (fornax pull <alias>):");
            int w = known.stream().mapToInt(m -> m.id().length()).max().orElse(0);
            for (ModelSet m : known)
                out.printf("  %-" + w + "s  %-13s  %s%n", m.id(), m.kind().name().toLowerCase(Locale.ROOT), m.title());
            out.println();
        }
        if (offline) {
            if (known.isEmpty()) out.println("Nothing in the catalogue matches.");
            out.println("Hugging Face wasn't searched: HF_HUB_OFFLINE is set.");
            return known.isEmpty() ? 1 : 0;
        }
        List<Hit> hits = hub(words);
        if (hits.isEmpty()) {
            out.println("No GGUF repos on " + endpoint.getHost() + " match.");
            return known.isEmpty() ? 1 : 0;
        }
        out.println("On " + endpoint.getHost() + ", not checked by Fornax (licenses are as each repo's owner wrote them):");
        int w = hits.stream().mapToInt(h -> h.repo().length()).max().orElse(0);
        for (Hit h : hits)
            out.printf("  %-" + w + "s  %s%s%n", h.repo(), h.license() == null ? "no license given" : h.license(), h.gated() ? "  (gated)" : "");
        out.println("A repo's files and their sizes: fornax pull <org/name>");
        return 0;
    }

    /** The catalogue's models with every word in their id, kind or title. */
    static List<ModelSet> catalogue(String words) {
        String[] each = words.toLowerCase(Locale.ROOT).split("\\s+");
        return ModelCatalog.all().stream().filter(m -> {
            String text = (m.id() + " " + m.kind() + " " + m.title()).toLowerCase(Locale.ROOT);
            for (String word : each) if (!text.contains(word)) return false;
            return true;
        }).toList();
    }

    /** The Hub's own order, which isn't by downloads: those don't say that a model is safe or good. */
    List<Hit> hub(String words) throws IOException {
        URI uri = URI.create(endpoint.toString().replaceAll("/+$", "") + "/api/models?search="
                + URLEncoder.encode(words, StandardCharsets.UTF_8) + "&filter=gguf&limit=" + LIMIT + "&expand%5B%5D=gated&expand%5B%5D=tags");
        String body = get(uri);
        Object json;
        try { json = Json.parse(body); }
        catch (IllegalArgumentException | StackOverflowError e) { throw protocol("the answer isn't JSON"); }   // nested too deep, say
        if (!(json instanceof List<?> found)) throw protocol("the answer isn't a list of models");
        List<Hit> hits = new ArrayList<>();
        for (Object o : found) {
            if (hits.size() == LIMIT) break;
            if (!(o instanceof Map<?, ?> m) || !(m.get("id") instanceof String id) || !REPO.matcher(id).matches()) continue;
            String license = null;
            if (m.get("tags") instanceof List<?> tags)
                for (Object t : tags)
                    if (license == null && t instanceof String s && s.startsWith("license:")) license = plain(s.substring(8));
            Object gated = m.get("gated");   // false, "auto" or "manual"; anything but false is worth saying
            hits.add(new Hit(id, license == null || license.isBlank() ? null : license, gated != null && !Boolean.FALSE.equals(gated)));
        }
        return hits;
    }

    /** Printable ASCII, and not much of it: no escape sequences, and nothing that reverses or hides text. */
    static String plain(String s) {
        String p = s.replaceAll("[^\\x20-\\x7e]", "");
        return p.length() > 40 ? p.substring(0, 40) + "..." : p;
    }

    /** The body of a 200. The whole answer is in time or it fails: the client's own timeout ends at the headers. */
    private String get(URI uri) throws IOException {
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(timeout).build();
        HttpRequest req;
        try { req = HttpRequest.newBuilder(uri).header("User-Agent", "fornax").timeout(timeout).build(); }
        catch (IllegalArgumentException e) {   // its message quotes the address, and a host it can't read is null
            throw new HubException(Reason.PROTOCOL, null, "Fornax can't search at the HF_ENDPOINT address: it needs http:// or https://, and a host name without underscores");
        }
        long end = System.nanoTime() + timeout.toNanos();
        HttpResponse<InputStream> r;
        try { r = http.send(req, HttpResponse.BodyHandlers.ofInputStream()); }
        catch (InterruptedException e) { throw interrupted(); }
        catch (HttpTimeoutException | ConnectException | UnknownHostException e) { throw e; }
        catch (IOException e) { throw protocol("the answer isn't HTTP, or broke off"); }   // its message can quote the server's bytes
        try (InputStream in = r.body()) {
            switch (r.statusCode()) {
                case 200 -> { }
                case 429 -> throw new HubException(Reason.RATE_LIMITED, null, "rate limited by " + endpoint.getHost() + " (HTTP 429). Try again later.");
                default -> throw protocol("HTTP " + r.statusCode());
            }
            CompletableFuture<byte[]> read = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                try { read.complete(in.readNBytes(MAX_BODY + 1)); }
                catch (Throwable e) { read.completeExceptionally(e); }
            });
            byte[] b;
            try { b = read.get(Math.max(1, end - System.nanoTime()), TimeUnit.NANOSECONDS); }
            catch (TimeoutException e) { throw new HttpTimeoutException("the answer took too long"); }
            catch (ExecutionException e) { throw new IOException("the answer broke off", e.getCause()); }
            catch (InterruptedException e) { throw interrupted(); }
            if (b.length > MAX_BODY) throw protocol("the answer is too long");
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    private static IOException interrupted() {
        Thread.currentThread().interrupt();
        return new InterruptedIOException("interrupted");
    }

    private HubException protocol(String what) {
        return new HubException(Reason.PROTOCOL, null, "searching " + endpoint.getHost() + " failed: " + what);
    }
}
