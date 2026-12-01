package org.liberationdata.fornax.cli;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.cli.Args.UsageException;
import org.liberationdata.fornax.hub.HubException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** {@code fornax search} against a fake Hub on localhost. No network. */
class SearchTest {
    HttpServer server;
    final List<String> queries = new CopyOnWriteArrayList<>(), auth = new CopyOnWriteArrayList<>();
    final CountDownLatch stall = new CountDownLatch(1);
    volatile String body = "[]";
    volatile int status = 200;
    volatile boolean stalls;
    ByteArrayOutputStream out = new ByteArrayOutputStream();

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", x -> {
            queries.add(x.getRequestURI().getRawPath() + "?" + x.getRequestURI().getRawQuery());
            auth.add(String.valueOf(x.getRequestHeaders().getFirst("Authorization")));
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            if (status == 302) x.getResponseHeaders().set("Location", "/elsewhere");
            x.sendResponseHeaders(status, 0);
            try (var os = x.getResponseBody()) {
                os.write(b);
                os.flush();
                if (stalls) stall.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        server.start();
    }

    @AfterEach void stop() {
        stall.countDown();
        server.stop(0);
    }

    Search search(boolean offline, Duration timeout) {
        return new Search(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), offline, timeout, new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    int run(boolean offline, String... argv) throws IOException {
        return search(offline, Duration.ofSeconds(20)).run(Args.parse(List.of(argv), Search.OPTIONS, Set.of(), Map.of()));
    }

    String text() { return out.toString(StandardCharsets.UTF_8); }

    @Test void theCatalogueComesFirst() throws IOException {
        body = """
                [{"id": "acme/Qwen3-GGUF", "gated": false, "tags": ["gguf", "license:apache-2.0"]},
                 {"id": "acme/Other-GGUF", "gated": "manual", "tags": ["gguf"]}]""";
        assertEquals(0, run(false, "qwen3-0.6b"));
        assertTrue(text().indexOf("In Fornax's catalogue") < text().indexOf("not checked by Fornax"), text());
        assertTrue(text().contains("qwen3-0.6b") && text().contains("as each repo's owner wrote them"), text());
        assertTrue(text().matches("(?s).*acme/Qwen3-GGUF +apache-2\\.0\\R.*"), text());
        assertTrue(text().matches("(?s).*acme/Other-GGUF +no license given  \\(gated\\).*"), text());
    }

    @Test void wordsAreEncodedAndNoTokenIsSent() throws IOException {
        assertEquals(1, run(false, "zz&limit=9", "a#b"));
        assertEquals(List.of("/api/models?search=zz%26limit%3D9+a%23b&filter=gguf&limit=20&expand%5B%5D=gated&expand%5B%5D=tags"), queries);
        assertEquals(List.of("null"), auth);
    }

    @Test void whatIsNotARepoIdIsDropped() throws IOException {
        body = """
                [{"id": "--help/x"}, {"id": "a/b; rm -rf ~"}, {"id": "a/b/c"}, {"id": "../etc"}, {"id": "a/\\u001b[31mb"}, {"id": "a/b\\n"},
                 {"id": 3}, {}, "x", {"id": "good/one"}]""";
        assertEquals(List.of(new Search.Hit("good/one", null, false)), search(false, Duration.ofSeconds(20)).hub("x"));
    }

    @Test void aLicenseIsPrintedWithoutEscapes() throws IOException {
        body = "[{\"id\": \"a/b\", \"tags\": [\"license:\\u001b[2Jm\\u202eit\\u009b\\r\\n" + "x".repeat(99) + "\"]}]";
        String license = search(false, Duration.ofSeconds(20)).hub("x").get(0).license();
        assertEquals("[2Jmit" + "x".repeat(34) + "...", license);
    }

    @Test void noMoreThanTheLimit() throws IOException {
        body = "[" + "{\"id\": \"a/b\"},".repeat(50) + "{\"id\": \"a/b\"}]";
        assertEquals(Search.LIMIT, search(false, Duration.ofSeconds(20)).hub("x").size());
    }

    @Test void anAddressThatCannotBeUsedIsNotQuoted() {
        for (String s : List.of("http://name:secret@my_hub:8080", "https://my_hub/secret", "http:///secret", "ftp://secret.example")) {
            Search search = new Search(URI.create(s), false, Duration.ofSeconds(20), new PrintStream(out, true, StandardCharsets.UTF_8));
            String message = assertThrows(HubException.class, () -> search.hub("x"), s).getMessage();
            assertTrue(message.contains("HF_ENDPOINT"), message);
            assertFalse(message.contains("secret") || message.contains("null"), message);
        }
    }

    @Test void offlineSearchesTheCatalogueOnly() throws IOException {
        assertEquals(0, run(true, "qwen3-0.6b"));
        assertEquals(1, run(true, "nothing-is-called-this"));
        assertTrue(text().contains("HF_HUB_OFFLINE is set"), text());
        assertEquals(List.of(), queries);
    }

    @Test void offlineIsReadFromTheEnvironment() throws IOException {
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        PrintStream print = new PrintStream(out, true, StandardCharsets.UTF_8);
        Args a = Args.parse(List.of("nothing-is-called-this"), Search.OPTIONS, Set.of(), Map.of());
        for (String v : List.of("1", "TRUE", " yes ", "on")) Search.from(Map.of("HF_HUB_OFFLINE", v), uri, print).run(a);
        assertEquals(List.of(), queries);
        // a token in the environment changes nothing
        Search.from(Map.of("HF_HUB_OFFLINE", "0", "HF_TOKEN", "hf_secret"), uri, print).run(a);
        assertEquals(List.of("null"), auth);
    }

    @Test void theServersBytesAreNotInTheError() throws Exception {
        try (ServerSocket raw = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (!raw.isClosed()) {
                    try (Socket s = raw.accept()) {
                        s.getInputStream().read(new byte[4096]);
                        s.getOutputStream().write("\u001b[2Jevil\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    } catch (IOException e) { /* closed, or the client hung up */ }
                }
            });
            Search s = new Search(URI.create("http://127.0.0.1:" + raw.getLocalPort()), false, Duration.ofSeconds(10), System.out);
            String message = assertThrows(HubException.class, () -> s.hub("x")).getMessage();
            assertFalse(message.contains("evil") || message.contains("\u001b"), message);
        }
    }

    @Test void answersItCannotUse() {
        for (String b : List.of("", "<html>", "{}", "[".repeat(200_000), "[]" + " ".repeat(Search.MAX_BODY))) {
            body = b;
            assertEquals(HubException.Reason.PROTOCOL, assertThrows(HubException.class, () -> search(false, Duration.ofSeconds(20)).hub("x")).reason());
        }
        body = "[]";
        status = 429;
        assertEquals(HubException.Reason.RATE_LIMITED, assertThrows(HubException.class, () -> search(false, Duration.ofSeconds(20)).hub("x")).reason());
        for (int s : new int[] {302, 500}) {
            status = s;
            assertThrows(HubException.class, () -> search(false, Duration.ofSeconds(20)).hub("x"));
        }
        assertTrue(queries.stream().noneMatch(q -> q.startsWith("/elsewhere")), queries.toString());
    }

    @Test void aBodyThatStallsTimesOut() {
        stalls = true;
        body = "[";
        assertTimeoutPreemptively(Duration.ofSeconds(15),
                () -> assertThrows(HttpTimeoutException.class, () -> search(false, Duration.ofSeconds(1)).hub("x")));
    }

    @Test void itNeedsWords() {
        assertThrows(UsageException.class, () -> run(false));
        assertThrows(UsageException.class, () -> run(false, " "));
        assertThrows(UsageException.class, () -> run(false, "x".repeat(Search.MAX_WORDS + 1)));
        assertEquals(List.of(), queries);
    }

    @Test void theCommandIsThere() {
        assertEquals(0, Main.run(new String[] {"help", "search"}, new PrintStream(out, true, StandardCharsets.UTF_8), System.err));
        assertTrue(text().contains("usage: fornax search"), text());
        assertEquals(2, Main.run(new String[] {"search"}, System.out, new PrintStream(out, true, StandardCharsets.UTF_8)));
    }
}
