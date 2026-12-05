package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The keys file as a server reads it: at start, which fails closed, and again while it runs, at most once a second. */
class KeysFileTest {
    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();
    final AtomicLong now = new AtomicLong(1_000_000_000_000L);

    KeysFile open(Path f) { return new KeysFile(f, null, logged::add, now::get); }

    /** Writes the file as {@code keys add} would leave it, readable by its owner alone, so there's no warning in the log. */
    static Path write(Path f, String content) throws java.io.IOException {
        Files.writeString(f, content);
        if (ApiKeys.posix()) Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        return f;
    }

    void tick() { now.addAndGet(KeysFile.INTERVAL_NANOS); }

    String startError(Path f) { return assertThrows(IllegalArgumentException.class, () -> open(f)).getMessage(); }

    @Test void anEmptyOrCommentsOnlyFileLetsNoRequestIn() throws Exception {
        Path f = dir.resolve("keys");
        for (String content : List.of("", "\n\n", "# nobody yet\n", "  # still nobody\n\n")) {
            write(f, content);
            KeysFile k = open(f);
            assertNotNull(k.current(), "read, not unreadable: " + content);
            assertEquals(0, k.current().size());
            assertNull(k.current().match(""));
            assertNull(k.current().match("fxk_anything"));
        }
        assertEquals("API keys: 0 (none: every request is refused)", logged.get(0));
    }

    @Test void eachStartupErrorSaysWhy() throws Exception {
        Path f = dir.resolve("keys");
        assertEquals("the API keys file " + f + " doesn't exist", startError(f));
        write(f, "laptop\n");
        assertEquals("the API keys file " + f + " is malformed: line 1: expected NAME sha256:HASH created=DATE", startError(f));
        write(f, ApiKeysTest.line("a", "1") + "\n" + ApiKeysTest.line("a", "2") + "\n");
        assertTrue(startError(f).endsWith("line 2: a duplicate name: line 1 has it too"));
        write(f, ApiKeysTest.line("default", "1") + "\n");
        assertTrue(startError(f).endsWith("line 1: the name default is reserved for --api-key's key"));
        write(f, ApiKeysTest.line("a", "1").replace("sha256:", "md5:") + "\n");
        assertTrue(startError(f).endsWith("line 1: an unknown hash tag (only sha256: is known)"));
        assertTrue(startError(dir).startsWith("the API keys file " + dir + " can't be read"), "a directory");
        assertTrue(logged.isEmpty(), "nothing logged as if it had started");
    }

    @Test void anUnreadableFileIsAStartupError() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "1") + "\n");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("-w-------"));
        assumeTrue(!Files.isReadable(f), "root reads anything");
        assertEquals("the API keys file " + f + " can't be read (permission denied)", startError(f));
    }

    @Test void aRevokedKeyIsRefusedFromTheNextLookButNotBefore() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "ka") + "\n" + ApiKeysTest.line("b", "kb") + "\n");
        KeysFile k = open(f);
        assertEquals("API keys: 2 (a, b)", logged.get(0));
        assertEquals("a", k.current().match("ka"));
        ApiKeys.revoke(f, "a");
        now.addAndGet(KeysFile.INTERVAL_NANOS - 1);
        assertEquals("a", k.current().match("ka"), "not looked at again within the second");
        now.addAndGet(1);
        assertNull(k.current().match("ka"));
        assertEquals("b", k.current().match("kb"));
        assertEquals("API keys: 1 (b)", logged.get(1));
        tick();
        k.current();
        assertEquals(2, logged.size(), "an unchanged file isn't parsed or logged again");
    }

    /** An editor can save twice in one second at the same size: the content's hash tells them apart. */
    @Test void aSameSizeSameTimeEditIsSeen() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "k1") + "\n");
        FileTime mtime = Files.getLastModifiedTime(f);
        long size = Files.size(f);
        KeysFile k = open(f);
        assertEquals("a", k.current().match("k1"));
        write(f, ApiKeysTest.line("a", "k2") + "\n");
        Files.setLastModifiedTime(f, mtime);
        assertEquals(size, Files.size(f));
        assertEquals(mtime, Files.getLastModifiedTime(f));
        tick();
        assertNull(k.current().match("k1"));
        assertEquals("a", k.current().match("k2"));
    }

    @Test void aFileThatTurnsBadRefusesEverythingIsLoggedOnceAndRecovers() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        KeysFile k = open(f);
        write(f, "a sha256:nothex created=2026-12-06\n");
        for (int i = 0; i < 5; i++) { tick(); assertNull(k.current(), "unreadable: every request a 503"); }
        assertEquals(List.of("API keys: 1 (a)", "the API keys file " + f + " is malformed: line 1: a sha256: hash is 64 lowercase hex "
                + "digits; every request is refused (503) until it is fixed"), logged);
        write(f, "a sha256:nothex created=2026-12-07\n");   // another bad file: said again
        tick();
        assertNull(k.current());
        assertEquals(3, logged.size());
        Files.delete(f);
        for (int i = 0; i < 3; i++) { tick(); assertNull(k.current()); }
        assertEquals("the API keys file " + f + " doesn't exist; every request is refused (503) until it is fixed", logged.get(3));
        assertEquals(4, logged.size(), "once, not per request");
        write(f, ApiKeysTest.line("a", "ka") + "\n");   // as it was before: recovers
        tick();
        assertEquals("a", k.current().match("ka"));
        assertEquals("API keys: 1 (a)", logged.get(4));
    }

    /** One key under two names, which revoking one name would leave working, is a malformed file at reload too: a 503. */
    @Test void theSameKeyUnderTwoNamesAtReloadRefusesEverything() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        KeysFile k = open(f);
        write(f, ApiKeysTest.line("a", "ka") + "\n" + ApiKeysTest.line("b", "ka") + "\n");
        for (int i = 0; i < 3; i++) { tick(); assertNull(k.current(), "every request a 503"); }
        assertEquals(List.of("API keys: 1 (a)", "the API keys file " + f + " is malformed: line 2: the same key as line 1: "
                + "revoking one name would leave it working; every request is refused (503) until it is fixed"), logged);
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        tick();
        assertEquals("a", k.current().match("ka"));
    }

    /**
     * The API key may be the same key as one of the file's lines: not refused (the file alone is checked for that), and
     * matched under the file's name; revoking that line leaves the API key working, as {@code --api-key} still says it.
     */
    @Test void theApiKeyMayBeTheSameKeyAsALine() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "sk-mine") + "\n");
        KeysFile k = new KeysFile(f, ApiKeys.digest("sk-mine"), logged::add, now::get);
        assertEquals("API keys: 2 (default, a)", logged.get(0));
        assertEquals("a", k.current().match("sk-mine"), "the file's name, the more specific");
        ApiKeys.revoke(f, "a");
        tick();
        assertEquals("default", k.current().match("sk-mine"));
    }

    @Test void theApiKeyIsKeptAcrossReloads() throws Exception {
        Path f = dir.resolve("keys");
        write(f, "");
        KeysFile k = new KeysFile(f, ApiKeys.digest("sk-mine"), logged::add, now::get);
        assertEquals("API keys: 1 (default)", logged.get(0));
        assertEquals("default", k.current().match("sk-mine"));
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        tick();
        assertEquals("default", k.current().match("sk-mine"));
        assertEquals("a", k.current().match("ka"));
        assertEquals("API keys: 2 (default, a)", logged.get(1));
    }

    @Test void aFileOthersMayReadIsWarnedOfAtStart() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = dir.resolve("keys");
        write(f, "");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        open(f);
        assertEquals(1, logged.size(), "no warning for 0600: " + logged);
        // the advice takes away only what was warned of: a server reading through its group must keep reading
        for (var c : List.of(List.of("rw-r-----", "group", "chmod g-r it, unless the server reads it through its group"),
                List.of("rw----r--", "others", "chmod o-r it"),
                List.of("rw-r--r--", "group and others", "chmod go-r it (o-r if the server reads it through its group)"))) {
            logged.clear();
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString(c.get(0)));
            open(f);
            assertEquals("warning: the API keys file " + f + " is readable by " + c.get(1) + "; " + c.get(2), logged.get(1));
        }
    }

    /** Requests that come while one looks at the file don't wait for it: they go on with the keys there are. */
    @Test void onlyOneRequestLooksAtATime() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        var inLook = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        AtomicLong calls = new AtomicLong();
        // the clock is read inside the look: block there, on the second read of a look, to hold the lock
        KeysFile k = new KeysFile(f, null, logged::add, () -> {
            long t = now.get();
            if (Thread.currentThread().getName().equals("looker") && calls.incrementAndGet() == 2) {
                inLook.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return t;
        });
        tick();
        Thread looker = new Thread(k::current, "looker");
        looker.start();
        assertTrue(inLook.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals("a", k.current().match("ka"), "answered at once with the keys it has");
        release.countDown();
        looker.join(5000);
        assertFalse(looker.isAlive());
    }
}
