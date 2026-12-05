package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The keys file: its format, its names, and how {@code add} and {@code revoke} write it. */
class ApiKeysTest {
    @TempDir Path dir;

    static String hex(String key) { return HexFormat.of().formatHex(ApiKeys.digest(key)); }

    static String line(String name, String key) { return name + " sha256:" + hex(key) + " created=2026-12-06"; }

    static String reason(String content) {
        return assertThrows(IllegalArgumentException.class, () -> ApiKeys.parse(content.getBytes(StandardCharsets.UTF_8))).getMessage();
    }

    @Test void aKeyIsFxkAndBase64urlOf32RandomBytesAndItsHashIsSha256OfItsUtf8() throws Exception {
        Path f = dir.resolve("keys");
        String key = ApiKeys.add(f, "laptop");
        assertTrue(key.startsWith("fxk_"), key);
        String body = key.substring(4);
        assertEquals(43, body.length(), "32 bytes, unpadded");
        assertTrue(body.matches("[A-Za-z0-9_-]+"), body);
        assertEquals(32, Base64.getUrlDecoder().decode(body).length);
        byte[] expected = java.security.MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        String text = Files.readString(f);
        assertEquals("laptop sha256:" + HexFormat.of().formatHex(expected) + " created=" + LocalDate.now() + "\n", text);
        assertFalse(text.contains(key), "the file holds the hash, never the key");
        assertNotEquals(key, ApiKeys.add(f, "phone"), "each key is new");
    }

    @Test void parsesCommentsBlanksAndKeys() {
        String text = "# who may call\n\n  # indented comment\nlaptop sha256:" + hex("a") + " created=2026-12-06\r\n"
                + "ci.runner-2\tsha256:" + hex("b") + "   created=2025-01-31\n";
        var lines = ApiKeys.parse(text.getBytes(StandardCharsets.UTF_8));
        assertEquals(5, lines.size());
        assertNull(lines.get(0).name());
        assertEquals("laptop", lines.get(3).name());
        assertArrayEquals(ApiKeys.digest("a"), lines.get(3).digest());
        assertEquals(LocalDate.of(2025, 1, 31), lines.get(4).created());
        assertEquals(0, ApiKeys.parse(new byte[0]).size());
    }

    @Test void eachMalformedLineIsRefusedByNumberWithoutQuotingIt() {
        String h = hex("a");
        assertEquals("line 1: expected NAME sha256:HASH created=DATE", reason("laptop sha256:" + h));
        assertEquals("line 1: expected NAME sha256:HASH created=DATE", reason("laptop sha256:" + h + " created=2026-12-06 extra"));
        assertTrue(reason("Laptop sha256:" + h + " created=2026-12-06").startsWith("line 1: a name is"));
        assertTrue(reason("x".repeat(65) + " sha256:" + h + " created=2026-12-06").startsWith("line 1: a name is"));
        assertTrue(reason("-x sha256:" + h + " created=2026-12-06").startsWith("line 1: a name is"));
        assertTrue(reason("default sha256:" + h + " created=2026-12-06").contains("reserved"));
        assertTrue(reason("fxk_ci sha256:" + h + " created=2026-12-06").startsWith("line 1: a name is"));
        assertEquals("line 3: a duplicate name: line 1 has it too",
                reason(line("a", "1") + "\n# c\n" + line("a", "2")));
        assertEquals("line 2: the same key as line 1: revoking one name would leave it working",
                reason("a sha256:" + h + " created=2026-12-06\nb sha256:" + h + " created=2026-12-06"));
        assertEquals("line 1: an unknown hash tag (only sha256: is known)", reason("a argon2:" + h + " created=2026-12-06"));
        assertEquals("line 1: an unknown hash tag (only sha256: is known)", reason("a SHA256:" + h + " created=2026-12-06"));
        assertEquals("line 1: expected a tagged hash, sha256:HASH", reason("a " + h + " created=2026-12-06"));
        assertTrue(reason("a sha256:" + h.toUpperCase() + " created=2026-12-06").contains("64 lowercase hex"));
        assertTrue(reason("a sha256:" + h.substring(1) + " created=2026-12-06").contains("64 lowercase hex"));
        assertEquals("line 1: expected created=DATE", reason("a sha256:" + h + " made=2026-12-06"));
        assertTrue(reason("a sha256:" + h + " created=2026-13-06").contains("a date"));
        assertEquals("it isn't UTF-8 text", assertThrows(IllegalArgumentException.class,
                () -> ApiKeys.parse(new byte[]{'a', ' ', (byte) 0xff})).getMessage());
        // a key pasted where a line belongs isn't repeated in the reason
        String pasted = "fxk_" + "A".repeat(43);
        assertFalse(reason(pasted).contains(pasted));
    }

    @Test void namesAndTheReservedName() throws Exception {
        for (String ok : List.of("a", "0", "laptop", "ci.runner_2-b", "x".repeat(64))) assertTrue(ApiKeys.validName(ok), ok);
        for (String bad : List.of("", "default", "Laptop", ".a", "_a", "-a", "a b", "a/b", "x".repeat(65), "café", "a\n",
                "fxk_ci"))   // a name is logged, and the logs never have the key prefix in them
            assertFalse(ApiKeys.validName(bad), bad);
        assertFalse(ApiKeys.validName(null));
        Path f = dir.resolve("keys");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "default")).getMessage().contains("reserved"));
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "Bad Name"));
        assertFalse(Files.exists(f), "nothing written for a refused name");
        ApiKeys.add(f, "laptop");
        String before = Files.readString(f);
        assertEquals("there is already a key of that name in " + f,
                assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "laptop")).getMessage());
        assertEquals(before, Files.readString(f));
    }

    @Test void addRevokeAndListKeepEveryOtherLine() throws Exception {
        Path f = dir.resolve("keys");
        Files.writeString(f, "# mine\n\n" + line("old", "k"));   // no final newline
        ApiKeys.add(f, "laptop");
        ApiKeys.add(f, "phone");
        assertEquals(List.of("old", "laptop", "phone"), ApiKeys.list(f).stream().map(ApiKeys.Entry::name).toList());
        assertEquals(LocalDate.of(2026, 12, 6), ApiKeys.list(f).get(0).created());
        ApiKeys.revoke(f, "laptop");
        String text = Files.readString(f);
        assertTrue(text.startsWith("# mine\n\n" + line("old", "k") + "\nphone sha256:"), text);
        assertFalse(text.contains("laptop"));
        assertEquals("there is no key of that name in " + f,
                assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(f, "laptop")).getMessage());
        assertThrows(NoSuchFileException.class, () -> ApiKeys.revoke(dir.resolve("none"), "a"));
        assertThrows(NoSuchFileException.class, () -> ApiKeys.list(dir.resolve("none")));
        // a malformed file is never written to
        Files.writeString(f, "garbage\n");
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "c"));
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(f, "c"));
        assertEquals("garbage\n", Files.readString(f));
    }

    @Test void aNewFileIsOwnerOnlyFromItsCreationAndARewriteKeepsItsPermissions() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = dir.resolve("keys");
        ApiKeys.add(f, "a");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("keys.lock"))));
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r-----"));   // say, a server in the group
        ApiKeys.add(f, "b");
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
    }

    /** A server that reads the file through its group still can after a rewrite: the new file keeps the old one's group. */
    @Test void aRewriteKeepsTheFilesGroup() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = dir.resolve("keys");
        ApiKeys.add(f, "a");
        var groups = f.getFileSystem().getUserPrincipalLookupService();
        var primary = Files.readAttributes(f, PosixFileAttributes.class).group();
        Process id = new ProcessBuilder("id", "-Gn").start();
        String other = java.util.Arrays.stream(new String(id.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip().split("\\s+"))
                .filter(g -> !g.equals(primary.getName())).findFirst().orElse(null);
        assumeTrue(other != null, "needs a second group to be in");
        var group = groups.lookupPrincipalByGroupName(other);
        Files.getFileAttributeView(f, PosixFileAttributeView.class).setGroup(group);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r-----"));   // say, a server in that group
        ApiKeys.add(f, "b");
        assertEquals(group, Files.readAttributes(f, PosixFileAttributes.class).group());
        ApiKeys.revoke(f, "a");
        assertEquals(group, Files.readAttributes(f, PosixFileAttributes.class).group());
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
    }

    /**
     * A writer who can't give the rewrite the old file's group (not in it) gives the group no access, rather than the
     * old group's read to the writer's own group.
     */
    @Test void aGroupThatCantBeKeptGetsNoAccess() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Process id = new ProcessBuilder("id", "-Gn").start();
        List<String> mine = List.of(new String(id.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip().split("\\s+"));
        assumeTrue(!mine.contains("root"), "needs a group the writer isn't in");
        Path tmp = Files.writeString(dir.resolve("tmp"), "content");
        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        var root = dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("root");
        ApiKeys.keepAccess(tmp, old(tmp, root, "rw-r-----"));
        assertNotEquals(root, Files.readAttributes(tmp, PosixFileAttributes.class).group());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(tmp)));
    }

    /**
     * Whoever may write the directory could swap the temporary file for a link before its chgrp and chmod: they act on
     * the link, refusing it, never on what it points to.
     */
    @Test void keepingAccessNeverFollowsALink() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX links");
        Path victim = Files.writeString(dir.resolve("victim"), "x");
        Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rw-------"));
        Path link = Files.createSymbolicLink(dir.resolve("tmp"), victim);
        var group = Files.readAttributes(victim, PosixFileAttributes.class).group();
        assertThrows(java.io.IOException.class, () -> ApiKeys.keepAccess(link, old(victim, group, "rw-rw-rw-")));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(victim)));
    }

    @Test void aFileSomeoneElseOwnsIsntRewritten() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX owners");
        var users = dir.getFileSystem().getUserPrincipalLookupService();
        var me = Files.getOwner(dir);
        var root = users.lookupPrincipalByName("root");
        assumeTrue(!me.equals(root), "not run as root");
        ApiKeys.sameOwner(me, me);
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.sameOwner(me, root));
        assertTrue(e.getMessage().contains("belongs to root") && e.getMessage().contains("sudo -u root"), e.getMessage());
    }

    /**
     * The refusal comes before the lock file is made, and leaves nothing in the directory: a lock file of the refused
     * writer's would lock the owner out. A link in a directory of mine to a file root owns stands in for that file.
     */
    @Test void aFileSomeoneElseOwnsIsRefusedLeavingNothingBehind() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX owners");
        Path roots = Path.of("/etc/passwd");
        assumeTrue(Files.exists(roots) && !Files.getOwner(roots).equals(Files.getOwner(dir)), "a file someone else owns");
        Path link = Files.createSymbolicLink(dir.resolve("keys"), roots);
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.ownedByWriter(link));
        try (var left = Files.list(dir)) { assertEquals(List.of(link), left.toList()); }
        ApiKeys.ownedByWriter(dir.resolve("missing"));   // add's first key: nothing to check
        Path mine = Files.writeString(dir.resolve("mine"), "");
        ApiKeys.ownedByWriter(mine);
        try (var left = Files.list(dir)) { assertEquals(2, left.count()); }
    }

    /** A file's attributes as {@code keepAccess} reads the old file's: these group and permissions, the rest its own. */
    static PosixFileAttributes old(Path file, java.nio.file.attribute.GroupPrincipal group, String mode) throws Exception {
        PosixFileAttributes a = Files.readAttributes(file, PosixFileAttributes.class);
        return new PosixFileAttributes() {
            public java.nio.file.attribute.UserPrincipal owner() { return a.owner(); }
            public java.nio.file.attribute.GroupPrincipal group() { return group; }
            public java.util.Set<java.nio.file.attribute.PosixFilePermission> permissions() { return PosixFilePermissions.fromString(mode); }
            public java.nio.file.attribute.FileTime lastModifiedTime() { return a.lastModifiedTime(); }
            public java.nio.file.attribute.FileTime lastAccessTime() { return a.lastAccessTime(); }
            public java.nio.file.attribute.FileTime creationTime() { return a.creationTime(); }
            public boolean isRegularFile() { return a.isRegularFile(); }
            public boolean isDirectory() { return a.isDirectory(); }
            public boolean isSymbolicLink() { return a.isSymbolicLink(); }
            public boolean isOther() { return a.isOther(); }
            public long size() { return a.size(); }
            public Object fileKey() { return a.fileKey(); }
        };
    }

    /**
     * The file is replaced by a rename, not written in place: a reader that opened the old file still reads it whole
     * (on POSIX, the old inode), and no temporary file is left behind.
     */
    @Test void aWriteReplacesTheFileAtomically() throws Exception {
        Path f = dir.resolve("keys");
        ApiKeys.add(f, "a");
        String before = Files.readString(f);
        Object inode = ApiKeys.posix() ? Files.getAttribute(f, "unix:ino") : null;
        try (FileChannel old = FileChannel.open(f, StandardOpenOption.READ)) {
            ApiKeys.add(f, "b");
            ApiKeys.revoke(f, "a");
            if (ApiKeys.posix()) {
                assertNotEquals(inode, Files.getAttribute(f, "unix:ino"), "a new file, renamed over the old");
                ByteBuffer b = ByteBuffer.allocate(4096);
                old.read(b, 0);
                assertEquals(before, new String(b.array(), 0, b.position(), StandardCharsets.UTF_8), "the old file untouched");
            }
        }
        try (var listing = Files.list(dir)) {
            assertEquals(List.of("keys", "keys.lock"), listing.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    /** As the guide's {@code keys add laptop --file ~/.config/fornax/keys} on a machine with no such directory yet. */
    @Test void addMakesAMissingDirectoryOwnerOnly() throws Exception {
        Path f = dir.resolve("config").resolve("fornax").resolve("keys");
        ApiKeys.add(f, "laptop");
        assertEquals(List.of("laptop"), ApiKeys.list(f).stream().map(ApiKeys.Entry::name).toList());
        if (ApiKeys.posix()) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f.getParent())));
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f.getParent().getParent())));
        }
        assertThrows(NoSuchFileException.class, () -> ApiKeys.revoke(dir.resolve("none").resolve("keys"), "a"), "revoke makes nothing");
        assertFalse(Files.exists(dir.resolve("none")));
    }

    @Test void aLinkedFileIsWrittenThroughTheLink() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX links");
        Path real = Files.createDirectories(dir.resolve("etc")).resolve("keys"), link = dir.resolve("keys");
        Files.writeString(real, "");
        Files.createSymbolicLink(link, real);
        ApiKeys.add(link, "a");
        ApiKeys.add(link, "b");
        ApiKeys.revoke(link, "a");
        assertTrue(Files.isSymbolicLink(link), "still a link");
        assertEquals(List.of("b"), ApiKeys.list(real).stream().map(ApiKeys.Entry::name).toList());
    }

    @Test void concurrentAddsLoseNoLine() throws Exception {
        Path f = dir.resolve("keys");
        int n = 24;
        var pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<String>> adds = new ArrayList<>();
            for (int i = 0; i < n; i++) { String name = "k" + i; adds.add(() -> ApiKeys.add(f, name)); }
            List<String> keys = new ArrayList<>();
            for (Future<String> k : pool.invokeAll(adds)) keys.add(k.get());
            var listed = ApiKeys.list(f);
            assertEquals(n, listed.size());
            var set = KeySet.of(null, ApiKeys.parse(Files.readAllBytes(f)));
            for (int i = 0; i < n; i++) assertEquals("k" + i, set.match(keys.get(i)));
        } finally {
            pool.shutdownNow();
        }
    }
}
