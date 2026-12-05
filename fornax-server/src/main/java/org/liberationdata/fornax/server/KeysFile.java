package org.liberationdata.fornax.server;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * A server's keys file ({@link ApiKeys}), read at start and looked at again while it runs, so that a key revoked
 * stops working without a restart.
 *
 * <p>At start, a file that can't be read or is malformed (over {@link ApiKeys#MAX_BYTES} included) is an
 * {@link IllegalArgumentException} with the reason: the server doesn't start. So, on POSIX, is one that its group or
 * others may write, or that is in a directory they may write ({@link #othersMayWrite}): they could add a key of their
 * own. An empty file, or one of comments only, is a server no key opens, never one left open.
 *
 * <p>While it runs, a request looks at the file at most once a second ({@link #current}): it reads it, and compares
 * a hash of its content with the last one's, re-parsing only if it changed. Content rather than the modified time or
 * the size, as an editor can save twice in one second at the same size. One request does the look; the others
 * meanwhile go on with the keys they have rather than wait for it ({@link #looking}), so no request waits on another,
 * and none longer than one read of the file. But not for ever: once a look has gone {@link #STALE_NANOS} without
 * finishing (a stalled network or FUSE file system), every request is refused (503), as a key revoked meanwhile would
 * otherwise keep working as long as the file system hangs. Timed from the look's start, not the last look's end: after
 * a quiet spell the keys are old, but a look just begun isn't a stalled one. A file that turns unreadable,
 * malformed or writable by others, or a look that fails in any other way, leaves no keys: every request is refused
 * (503) until it is good again, and the reason is logged once per change of the file, not per request; the write
 * bits are checked at each look, as they cost a stat or two next to the read. A request already under way when its
 * key is revoked runs to its end: a long streaming chat outlives it.
 */
final class KeysFile {
    /** How often a request may look at the file. */
    static final long INTERVAL_NANOS = 1_000_000_000L;

    /** How long a look may be under way before requests are refused rather than given the keys there are. */
    static final long STALE_NANOS = 5 * INTERVAL_NANOS;

    /** How the file is read: {@link ApiKeys#read}, bounded; a test's may block. */
    interface Reader { byte[] read(Path path) throws IOException; }

    private final Path path;
    private final byte[] defaultDigest;
    private final Consumer<String> log;
    private final LongSupplier nanos;
    private final Reader reader;
    /**
     * When the look under way began, by {@link #nanos}; null when none is. Taken by a compare-and-set that carries the
     * start, so a request that finds it taken also finds when, never an earlier look's time.
     */
    private final AtomicReference<Long> looking = new AtomicReference<>();
    /** Whether a stalled look has been logged: once a stall, cleared when a look finishes. */
    private final AtomicBoolean stallLogged = new AtomicBoolean();
    /** When the file was last looked at, by {@link #nanos}. */
    private volatile long lookedAt;
    /** The keys, or null while the file can't be read or is malformed. */
    private volatile KeySet keys;
    /** What the last look found: the content's hash, or the reason it couldn't be used. Under {@link #looking}. */
    private String seen;

    KeysFile(Path path, byte[] defaultDigest, Consumer<String> log, LongSupplier nanos) {
        this(path, defaultDigest, log, nanos, p -> ApiKeys.read(p));
    }

    /**
     * Reads the file, and logs its keys (and a warning when others may read it).
     *
     * @param defaultDigest the SHA-256 of {@link FornaxServer.Builder#apiKey}'s key, or null
     * @throws IllegalArgumentException when it can't be read, is malformed, or others may write it: its path and the
     *                                  reason
     */
    KeysFile(Path path, byte[] defaultDigest, Consumer<String> log, LongSupplier nanos, Reader reader) {
        this.path = path;
        this.defaultDigest = defaultDigest == null ? null : defaultDigest.clone();
        this.log = log;
        this.nanos = nanos;
        this.reader = reader;
        byte[] content;
        try { content = reader.read(path); }
        catch (IOException e) { throw new IllegalArgumentException("the API keys file " + path + " " + reason(e)); }
        catch (IllegalArgumentException e) { throw malformed(e); }
        try { keys = KeySet.of(this.defaultDigest, ApiKeys.parse(content)); }
        catch (IllegalArgumentException e) { throw malformed(e); }
        String writable = othersMayWrite(path);
        if (writable != null) throw new IllegalArgumentException("the API keys file " + path + " " + writable);
        seen = fingerprint(content);
        lookedAt = nanos.getAsLong();
        log.accept(summary(keys));
        String others = othersMayRead(path);
        if (others != null)
            log.accept("warning: the API keys file " + path + " is readable by " + others + "; " + fix(others));
    }

    private IllegalArgumentException malformed(IllegalArgumentException e) {
        return new IllegalArgumentException("the API keys file " + path + " is malformed: " + e.getMessage());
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
     * while the file can't be read or is malformed, and while another request's look has been under way for
     * {@link #STALE_NANOS}.
     */
    KeySet current() {
        long now = nanos.getAsLong();
        if (now - lookedAt >= INTERVAL_NANOS) {
            Long started = looking.get();
            if (started == null && looking.compareAndSet(null, now)) {
                try {
                    if (nanos.getAsLong() - lookedAt >= INTERVAL_NANOS) {
                        try { look(); }
                        finally { lookedAt = nanos.getAsLong(); stallLogged.set(false); }
                    }
                } finally {
                    looking.set(null);
                }
            } else if ((started = looking.get()) != null && now - started >= STALE_NANOS) {
                if (stallLogged.compareAndSet(false, true))
                    log.accept("the API keys file " + path + " has been read for over " + STALE_NANOS / INTERVAL_NANOS
                            + " s without an answer (a stalled file system?); every request is refused (503) until it answers");
                return null;
            }
        }
        return keys;
    }

    /** Under {@link #looking}. Anything that goes wrong leaves no keys: a revoked key never outlives a failed look. */
    private void look() {
        try {
            byte[] content;
            try { content = reader.read(path); }
            catch (IOException e) { fail(reason(e)); return; }
            catch (IllegalArgumentException e) { fail("is malformed: " + e.getMessage()); return; }
            String writable = othersMayWrite(path);
            if (writable != null) { fail(writable); return; }
            String now = fingerprint(content);
            if (now.equals(seen)) return;
            try {
                KeySet next = KeySet.of(defaultDigest, ApiKeys.parse(content));
                seen = now;
                keys = next;
                log.accept(summary(next));
            } catch (IllegalArgumentException e) {
                fail("is malformed: " + e.getMessage());
                seen = now;   // the same bad content isn't parsed or logged again
            }
        } catch (RuntimeException | Error e) {
            fail("can't be read (" + e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "") + ")");
        }
    }

    /** No keys, and the reason logged if it isn't the last look's. */
    private void fail(String why) {
        keys = null;
        if (why.equals(seen)) return;
        seen = why;
        log.accept(failed(why));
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

    /**
     * Why the file isn't safe to take keys from, when its group or others may write it or the directory it is in (and,
     * for a link, each link's directory too, where whoever may write it could point it elsewhere), with the chmod that
     * fixes it; null when they can't, or off POSIX. Directories further up aren't checked. Called after the read, so a
     * file or link that can't be followed now is refused with the reason ({@link #reason}), never taken as safe:
     * whoever may write the directory could otherwise put a file of theirs there for the read and take it away before
     * this.
     */
    static String othersMayWrite(Path path) {
        if (!ApiKeys.posix()) return null;
        try {
            Path real = path.toRealPath();
            String who = ApiKeys.othersMayWrite(Files.getPosixFilePermissions(real));
            if (who != null)
                return "can be written by " + who + ", who could add a key of their own: chmod " + ApiKeys.chmodWho(who)
                        + "-w " + real;
            Set<Path> dirs = new LinkedHashSet<>(List.of(real.getParent()));
            Path link = path.toAbsolutePath();
            dirs.add(link.getParent().toRealPath());
            // each link of a chain: whoever may write the directory of a middle one could repoint it as well as the first's.
            // Bounded as the kernel bounds it, against a loop made after toRealPath
            for (int hops = 0; hops < 40 && Files.isSymbolicLink(link); hops++) {
                link = link.resolveSibling(Files.readSymbolicLink(link));
                dirs.add(link.toAbsolutePath().getParent().toRealPath());
            }
            for (Path dir : dirs) {
                who = ApiKeys.othersMayWrite(Files.getPosixFilePermissions(dir));
                if (who != null)
                    return "is in a directory writable by " + who + " (" + dir + "), who could put a file of their own in "
                            + "its place: " + ApiKeys.directoryAdvice(dir, who);
            }
            return null;
        } catch (IOException e) {
            return reason(e);
        } catch (UnsupportedOperationException e) {
            return null;
        }
    }

    /** "group", "others" or "group and others" when they may read the file, on POSIX; null when not, or elsewhere. */
    static String othersMayRead(Path path) {
        if (!ApiKeys.posix()) return null;
        Set<PosixFilePermission> p;
        try { p = Files.getPosixFilePermissions(path); }
        catch (IOException | UnsupportedOperationException e) { return null; }
        return ApiKeys.who(p.contains(PosixFilePermission.GROUP_READ), p.contains(PosixFilePermission.OTHERS_READ));
    }
}
