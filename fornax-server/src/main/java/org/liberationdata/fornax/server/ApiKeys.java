package org.liberationdata.fornax.server;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * A file of named API keys for {@link FornaxServer.Builder#keysFile}, which {@code fornax server keys} writes: one
 * line per key,
 *
 * <pre>
 * # who may call this server
 * laptop sha256:9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08 created=2026-12-06
 * </pre>
 *
 * a name, the SHA-256 of the key, and the day it was made; blank lines and {@code #} comments are kept as they are.
 * The file holds only hashes, so reading it gives no key away, and a key is shown once, when it is made
 * ({@link #add}). A name is a label for the logs and for revoking, not a permission: every key may do everything.
 *
 * <p>The hash is tagged ({@code sha256:}) so that another can be told apart later; a tag this version doesn't know
 * makes the file malformed rather than a line that is skipped, since a skipped line would be a key silently not
 * working, or, worse, read some other way. A fast hash is right here, where a password would need a slow one: a key
 * is 256 random bits, so there is no dictionary to try and nothing a slow hash would protect; and the server hashes
 * the presented token on every request, which a slow hash would make a cost an unauthenticated caller could impose.
 *
 * <p>{@link #add} and {@link #revoke} rewrite the file through a temporary file in its directory and a rename, so the
 * server, which re-reads it while it runs, sees the old file or the new one, never half of one; and they hold a lock
 * ({@code FILE.lock}, next to it) while they read and write, so two at once can't lose each other's line. A file they
 * create is readable by its owner alone (0600, and a directory {@code add} makes for it 0700) on POSIX systems; one they
 * rewrite keeps its permissions, and its group where the writer may set it; a file someone else owns is refused
 * ({@link #sameOwner}).
 */
public final class ApiKeys {
    private ApiKeys() {}

    /** What every key starts with, so that one is recognisable in a config file or a leak scanner. */
    public static final String PREFIX = "fxk_";

    /** The name {@link FornaxServer.Builder#apiKey}'s key goes by: refused in a file, where it would be ambiguous. */
    public static final String DEFAULT_NAME = "default";

    /**
     * A key's name: what is logged, so nothing a terminal or a log reader would act on (no spaces, no control
     * characters), and not starting with {@link #PREFIX}, which would put the key prefix in every log line it names.
     */
    private static final Pattern NAME = Pattern.compile("(?!" + PREFIX + ")[a-z0-9][a-z0-9._-]{0,63}");
    private static final String NAME_RULE = "1 to 64 of a-z 0-9 . _ - , starting with a letter or digit, and not with " + PREFIX;
    private static final Pattern HEX = Pattern.compile("[0-9a-f]{64}");
    private static final String TAG = "sha256";
    private static final SecureRandom RANDOM = new SecureRandom();
    /** A FileChannel lock is the process's, and a second channel's lock in the same JVM throws: one writer per JVM first. */
    private static final ReentrantLock WRITING = new ReentrantLock();

    /** A key in the file: its name and the day it was made, never its hash. */
    public record Entry(String name, LocalDate created) {
        public Entry {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(created, "created");
        }
    }

    /** A line of a file: its text as it was, and the key on it (null for a blank line or a comment). */
    record Line(String text, String name, byte[] digest, LocalDate created) {}

    /**
     * Whether a key may be called this: 1 to 64 of {@code a-z 0-9 . _ -}, starting with a letter or digit but not with
     * {@value #PREFIX}, and not {@value #DEFAULT_NAME}.
     */
    public static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches() && !name.equals(DEFAULT_NAME);
    }

    /**
     * Makes a key named {@code name} and adds its line to the file, creating the file, and its directories, if missing.
     *
     * @return the key, which isn't kept anywhere: the caller shows it once
     * @throws IllegalArgumentException for a name that isn't {@link #validName valid}, one the file already has, or a
     *                                  file that is malformed (its reason) or someone else's ({@link #sameOwner})
     * @throws IOException              when the file can't be read or written
     */
    public static String add(Path file, String name) throws IOException {
        checkName(name);
        Path target = real(file);
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String key = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String line = name + " " + TAG + ":" + HexFormat.of().formatHex(digest(key)) + " created=" + LocalDate.now();
        // a first key's directory (~/.config/fornax) is often missing too: made, readable by its owner alone
        Files.createDirectories(target.getParent(), ownerOnly(true));
        ownedByWriter(target);
        locked(target, () -> {
            String old = Files.exists(target) ? decode(Files.readAllBytes(target)) : "";
            for (Line l : lines(old))
                if (name.equals(l.name())) throw new IllegalArgumentException("there is already a key of that name in " + file);
            write(target, old + (old.isEmpty() || old.endsWith("\n") ? "" : "\n") + line + "\n");
        });
        return key;
    }

    /**
     * Removes the key named {@code name}, leaving every other line as it was. A server reading the file refuses the key
     * from its next look at the file, within a second, though a request already under way runs to its end.
     *
     * @throws IllegalArgumentException when the file has no key of that name, is malformed, or is someone else's
     *                                  ({@link #sameOwner})
     * @throws IOException              when the file can't be read or written (a missing one: {@link NoSuchFileException})
     */
    public static void revoke(Path file, String name) throws IOException {
        Objects.requireNonNull(name, "name");
        Path target = real(file);
        ownedByWriter(target);
        locked(target, () -> {
            List<Line> lines = lines(decode(Files.readAllBytes(target)));
            StringBuilder kept = new StringBuilder();
            boolean found = false;
            for (Line l : lines) {
                if (name.equals(l.name())) found = true;
                else kept.append(l.text()).append('\n');
            }
            if (!found) throw new IllegalArgumentException("there is no key of that name in " + file);
            write(target, kept.toString());
        });
    }

    /**
     * The keys in the file, in its order: names and dates, never hashes.
     *
     * @throws IllegalArgumentException when the file is malformed (its reason)
     * @throws IOException              when it can't be read (a missing one: {@link NoSuchFileException})
     */
    public static List<Entry> list(Path file) throws IOException {
        List<Entry> out = new ArrayList<>();
        for (Line l : parse(Files.readAllBytes(file))) if (l.name() != null) out.add(new Entry(l.name(), l.created()));
        return out;
    }

    // ---- the format ----

    /**
     * A file's lines, each checked: the reason for the first that is wrong, by its number, as an
     * {@link IllegalArgumentException}. A reason never quotes the line, which may be a key pasted where its hash belongs.
     */
    static List<Line> parse(byte[] content) { return lines(decode(content)); }

    private static List<Line> lines(String text) {
        List<Line> out = new ArrayList<>();
        Map<String, Integer> names = new HashMap<>();
        Map<String, Integer> hashes = new HashMap<>();   // one key under two names: revoking one would leave it working
        int number = 0;
        for (String raw : text.lines().toList()) {
            number++;
            String s = raw.strip();
            if (s.isEmpty() || s.startsWith("#")) { out.add(new Line(raw, null, null, null)); continue; }
            String[] f = s.split("[ \\t]+");
            if (f.length != 3)
                throw malformed(number, "expected NAME sha256:HASH created=DATE");
            if (!NAME.matcher(f[0]).matches())
                throw malformed(number, "a name is " + NAME_RULE);
            if (f[0].equals(DEFAULT_NAME))
                throw malformed(number, "the name " + DEFAULT_NAME + " is reserved for --api-key's key");
            Integer first = names.putIfAbsent(f[0], number);
            if (first != null) throw malformed(number, "a duplicate name: line " + first + " has it too");
            int colon = f[1].indexOf(':');
            if (colon < 0) throw malformed(number, "expected a tagged hash, sha256:HASH");
            if (!f[1].substring(0, colon).equals(TAG)) throw malformed(number, "an unknown hash tag (only sha256: is known)");
            String hex = f[1].substring(colon + 1);
            if (!HEX.matcher(hex).matches()) throw malformed(number, "a sha256: hash is 64 lowercase hex digits");
            Integer same = hashes.putIfAbsent(hex, number);
            if (same != null) throw malformed(number, "the same key as line " + same + ": revoking one name would leave it working");
            if (!f[2].startsWith("created=")) throw malformed(number, "expected created=DATE");
            LocalDate created;
            try { created = LocalDate.parse(f[2].substring("created=".length())); }
            catch (DateTimeParseException e) { throw malformed(number, "created= is a date, as 2026-12-06"); }
            out.add(new Line(raw, f[0], HexFormat.of().parseHex(hex), created));
        }
        return out;
    }

    private static IllegalArgumentException malformed(int line, String why) {
        return new IllegalArgumentException("line " + line + ": " + why);
    }

    /** UTF-8, strictly: a file that isn't is refused rather than read with replacement characters in its names. */
    private static String decode(byte[] content) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("it isn't UTF-8 text");
        }
    }

    private static void checkName(String name) {
        if (DEFAULT_NAME.equals(name))
            throw new IllegalArgumentException("the name " + DEFAULT_NAME + " is reserved for --api-key's key; choose another");
        if (!validName(name))
            throw new IllegalArgumentException("a key's name is " + NAME_RULE);
    }

    /** SHA-256 of the token's UTF-8 bytes: what the file holds, and what the server compares. */
    static byte[] digest(String token) { return digest(token.getBytes(StandardCharsets.UTF_8)); }

    /** SHA-256 of bytes, for the server's look at whether the file changed. */
    static byte[] digest(byte[] content) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(content);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JDK has SHA-256", e);
        }
    }

    // ---- writing ----

    /**
     * The file a link points to, when it is one: the rename then replaces the file, not the link (so a keys file
     * linked from where a server looks stays linked), and every path to it shares one lock.
     */
    private static Path real(Path file) throws IOException {
        return Files.exists(file) ? file.toRealPath() : file.toAbsolutePath();
    }

    private interface Edit { void run() throws IOException; }

    /**
     * Runs an edit under {@code FILE.lock}: this JVM's writers one at a time, then the file lock against other
     * processes (another {@code fornax server keys add}), so a read-then-write can't lose another's line.
     */
    private static void locked(Path file, Edit edit) throws IOException {
        Path lock = file.toAbsolutePath().resolveSibling(file.getFileName() + ".lock");
        WRITING.lock();
        try (FileChannel ch = FileChannel.open(lock, Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE), ownerOnly(false))) {
            ch.lock();   // released as the channel closes
            edit.run();
        } finally {
            WRITING.unlock();
        }
    }

    /**
     * Replaces the file's content all at once: a temporary file in the same directory, flushed to disk, renamed over
     * it. {@code ATOMIC_MOVE} where the file system has it (POSIX rename, Windows MoveFileEx); where it doesn't, a plain
     * replace, which a reader may catch between the old file's removal and the new one's arrival (the server then
     * answers 503 for that second, and recovers at its next look).
     */
    private static void write(Path file, String content) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        PosixFileAttributes keep = posix() && Files.exists(file) ? Files.readAttributes(file, PosixFileAttributes.class) : null;
        Path tmp = Files.createTempFile(dir, "." + file.getFileName() + ".", ".tmp", ownerOnly(false));
        try {
            if (keep != null) sameOwner(Files.getOwner(tmp, LinkOption.NOFOLLOW_LINKS), keep.owner());
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer b = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
                while (b.hasRemaining()) ch.write(b);
                ch.force(true);
            }
            if (keep != null) keepAccess(tmp, keep);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Refuses to rewrite a keys file someone else owns. A rewrite is a new file, owned by whoever writes it; run as
     * another user (root, say, through {@code sudo}), it would take the file from a server reading it as its owner, and
     * every request would be a 503. Giving it back with chown would mean root changing ownership in a directory
     * others may write, where a swapped link turns that into a chown of any file on the machine. So the owner runs it.
     */
    static void sameOwner(UserPrincipal writer, UserPrincipal owner) {
        if (!writer.equals(owner))   // an IAE, as a bad name is: the caller's to fix, said in words
            throw new IllegalArgumentException("the keys file belongs to " + owner.getName() + ": run this as that user (sudo -u "
                    + owner.getName() + " fornax server keys ...)");
    }

    /**
     * {@link #sameOwner}, before the lock is taken: a refused writer must leave nothing behind, and a {@code FILE.lock}
     * it made would be its own, 0600, which the file's owner, running the command the refusal names, could then not
     * open. Through a file made in the directory, as {@link #write}'s check is: its owner is who is writing. Nothing
     * to check for a file not there yet ({@link #add}'s first key), or off POSIX.
     */
    static void ownedByWriter(Path file) throws IOException {
        if (!posix() || !Files.exists(file)) return;
        Path probe = Files.createTempFile(file.getParent(), "." + file.getFileName() + ".", ".tmp", ownerOnly(false));
        try {
            sameOwner(Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS), Files.getOwner(file));
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    /**
     * Gives a rewrite the old file's group and permissions: a server that reads the file through its group (a
     * {@code 0640} shared with a service) must still read it after a rewrite. The group is kept where this user may set
     * it (one they are in); where not, the rename goes ahead, as revoking must not wait on it, but without the group's
     * permissions, which would otherwise go to the writer's group, one the old file never let in. The owner is the
     * writer's, who is the old owner ({@link #sameOwner}).
     *
     * <p>Through the directory ({@link SecureDirectoryStream}, where the platform has one) and never following a link:
     * whoever may write the directory could swap the temporary file for a link to another file, and a path's chgrp and
     * chmod would follow it. A link is then refused, and the write with it.
     */
    static void keepAccess(Path tmp, PosixFileAttributes old) throws IOException {
        try (DirectoryStream<Path> dir = Files.newDirectoryStream(tmp.toAbsolutePath().getParent())) {
            PosixFileAttributeView view = dir instanceof SecureDirectoryStream<Path> secure
                    ? secure.getFileAttributeView(tmp.getFileName(), PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                    : Files.getFileAttributeView(tmp, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            PosixFileAttributes now = view.readAttributes();
            boolean group = now.group().equals(old.group());
            try { if (!group) { view.setGroup(old.group()); group = true; } }
            catch (IOException e) { /* not permitted: the writer's own, which gets no access */ }
            Set<PosixFilePermission> mode = EnumSet.noneOf(PosixFilePermission.class);
            mode.addAll(old.permissions());
            if (!group) mode.removeAll(EnumSet.of(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE,
                    PosixFilePermission.GROUP_EXECUTE));
            view.setPermissions(mode);   // last: until now the file is 0600
        }
    }

    static boolean posix() { return FileSystems.getDefault().supportedFileAttributeViews().contains("posix"); }

    /** 0600 (0700 for a directory) as it is created, on POSIX: never a moment when others could open it. None elsewhere. */
    private static FileAttribute<?>[] ownerOnly(boolean directory) {
        if (!posix()) return new FileAttribute<?>[0];
        String mode = directory ? "rwx------" : "rw-------";
        return new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode))};
    }
}
