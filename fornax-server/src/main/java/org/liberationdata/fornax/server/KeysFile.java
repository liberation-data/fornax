package org.liberationdata.fornax.server;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * A server's keys file ({@link ApiKeys}), read at start and looked at again while it runs, so that a key revoked
 * stops working without a restart.
 *
 * <p>At start, a file that can't be read or is malformed is an {@link IllegalArgumentException} with the reason: the
 * server doesn't start. An empty file, or one of comments only, is a server no key opens, never one left open.
 *
 * <p>While it runs, a request looks at the file at most once a second ({@link #current}): it reads it, and compares
 * a hash of its content with the last one's, re-parsing only if it changed. Content rather than the modified time or
 * the size, as an editor can save twice in one second at the same size. One request does the look; the others
 * meanwhile go on with the keys they have rather than wait for it ({@link ReentrantLock#tryLock}), so no request waits
 * on another, and none longer than one read of the file. A file that turns unreadable or malformed leaves no keys:
 * every request is refused (503) until it is good again, and the reason is logged once per change of the file, not
 * per request. A request already under way when its key is revoked runs to its end: a long streaming chat outlives it.
 */
final class KeysFile {
    /** How often a request may look at the file. */
    static final long INTERVAL_NANOS = 1_000_000_000L;

    private final Path path;
    private final byte[] defaultDigest;
    private final Consumer<String> log;
    private final LongSupplier nanos;
    private final ReentrantLock looking = new ReentrantLock();
    /** When the file was last looked at, by {@link #nanos}. */
    private volatile long lookedAt;
    /** The keys, or null while the file can't be read or is malformed. */
    private volatile KeySet keys;
    /** What the last look found: the content's hash, or the reason it couldn't be read. Under {@link #looking}. */
    private String seen;

    /**
     * Reads the file, and logs its keys (and a warning when others may read it).
     *
     * @param defaultDigest the SHA-256 of {@link FornaxServer.Builder#apiKey}'s key, or null
     * @throws IllegalArgumentException when it can't be read or is malformed: its path and the reason
     */
    KeysFile(Path path, byte[] defaultDigest, Consumer<String> log, LongSupplier nanos) {
        this.path = path;
        this.defaultDigest = defaultDigest == null ? null : defaultDigest.clone();
        this.log = log;
        this.nanos = nanos;
        byte[] content;
        try { content = Files.readAllBytes(path); }
        catch (IOException e) { throw new IllegalArgumentException("the API keys file " + path + " " + reason(e)); }
        try { keys = KeySet.of(this.defaultDigest, ApiKeys.parse(content)); }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the API keys file " + path + " is malformed: " + e.getMessage());
        }
        seen = fingerprint(content);
        lookedAt = nanos.getAsLong();
        log.accept(summary(keys));
        String others = othersMayRead(path);
        if (others != null)
            log.accept("warning: the API keys file " + path + " is readable by " + others + "; " + fix(others));
    }

    /**
     * What to take away: only the bits warned of, never the owner's, and not the group's where the server reads the
     * file through its group (a service user's {@code 0640} file, which {@link ApiKeys} keeps on a rewrite), as a
     * {@code chmod 600} there would leave the server unable to read it, every request a 503.
     */
    private static String fix(String others) {
        return switch (others) {
            case "others" -> "chmod o-r it";
            case "group" -> "chmod g-r it, unless the server reads it through its group";
            default -> "chmod go-r it (o-r if the server reads it through its group)";
        };
    }

    /**
     * The keys to check a request against, the file looked at first if a second has passed since the last look; null
     * while the file can't be read or is malformed.
     */
    KeySet current() {
        if (nanos.getAsLong() - lookedAt >= INTERVAL_NANOS && looking.tryLock()) {
            try {
                if (nanos.getAsLong() - lookedAt >= INTERVAL_NANOS) {
                    look();
                    lookedAt = nanos.getAsLong();
                }
            } finally {
                looking.unlock();
            }
        }
        return keys;
    }

    private void look() {
        byte[] content;
        try { content = Files.readAllBytes(path); }
        catch (IOException e) {
            String why = reason(e);
            if (why.equals(seen)) return;
            seen = why;
            keys = null;
            log.accept(failed(why));
            return;
        }
        String now = fingerprint(content);
        if (now.equals(seen)) return;
        seen = now;
        try {
            keys = KeySet.of(defaultDigest, ApiKeys.parse(content));
            log.accept(summary(keys));
        } catch (IllegalArgumentException e) {
            keys = null;
            log.accept(failed("is malformed: " + e.getMessage()));
        }
    }

    /** A hash of the content: tagged, so no reason a read failed can equal one. */
    private static String fingerprint(byte[] content) { return "sha256:" + HexFormat.of().formatHex(ApiKeys.digest(content)); }

    private String failed(String why) {
        return "the API keys file " + path + " " + why + "; every request is refused (503) until it is fixed";
    }

    /** Why a read failed, in words, without the exception's class. */
    private static String reason(IOException e) {
        if (e instanceof NoSuchFileException) return "doesn't exist";
        if (e instanceof AccessDeniedException) return "can't be read (permission denied)";
        return "can't be read (" + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()) + ")";
    }

    /** {@code API keys: 2 (default, laptop)}: names only. */
    static String summary(KeySet keys) {
        return "API keys: " + keys.size()
                + (keys.size() == 0 ? " (none: every request is refused)" : " (" + String.join(", ", keys.names()) + ")");
    }

    /** "group", "others" or "group and others" when they may read the file, on POSIX; null when not, or elsewhere. */
    static String othersMayRead(Path path) {
        if (!ApiKeys.posix()) return null;
        Set<PosixFilePermission> p;
        try { p = Files.getPosixFilePermissions(path); }
        catch (IOException | UnsupportedOperationException e) { return null; }
        boolean group = p.contains(PosixFilePermission.GROUP_READ), others = p.contains(PosixFilePermission.OTHERS_READ);
        return group && others ? "group and others" : group ? "group" : others ? "others" : null;
    }
}
