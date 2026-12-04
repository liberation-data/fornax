package org.liberationdata.fornax;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;

/**
 * Native libraries packaged in Fornax's natives jars ({@code org.fornax4j:fornax-natives-<os>-<arch>-<backend>}), found
 * on the classpath and extracted to a cache directory, since a shared library can't be loaded from inside a jar.
 *
 * <p>A natives jar holds its libraries under {@code org/fornax4j/natives/<os>-<arch>-<backend>/}, for example
 * {@code org/fornax4j/natives/linux-x86_64-vulkan/libfornax_llama.so}. When jars for several backends are on the
 * classpath, the one named by {@code -Dfornax.backend} or {@code FORNAX_BACKEND} is used, else the first of
 * {@link #BACKENDS}. A library with one build for every backend (ONNX Runtime's) is under
 * {@code org/fornax4j/natives/<os>-<arch>/} instead ({@link #directory}). Libraries are extracted to {@code <cache>/<fornax version>/<os>-<arch>-<backend>/}, where
 * {@code <cache>} is {@code -Dfornax.cache.dir} or {@code FORNAX_CACHE_DIR}, else the platform's user cache directory
 * ({@code ~/Library/Caches/fornax} on macOS, {@code $XDG_CACHE_HOME/fornax} or {@code ~/.cache/fornax} elsewhere).
 */
final class BundledNatives {
    static final String ROOT = "org/fornax4j/natives/";

    /** Backends in order of preference when more than one is on the classpath: Metal is macOS only. */
    static final List<String> BACKENDS = List.of("metal", "cuda", "hip", "vulkan", "cpu");

    private BundledNatives() {}

    /** The extracted file for library {@code name} from a natives jar on the classpath, or empty if there is none. */
    static Optional<Path> find(String name) {
        ClassLoader loader = loader();
        String file = System.mapLibraryName(name);
        String platform = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        String dir = directory(loader, platform, file, requestedBackend());
        if (dir == null) return Optional.empty();
        try {
            // whoever can write to the directories above could put another in this one's place
            Path root = cacheRoot();
            boolean ours = makeOurs(root);
            Path versioned = root.toRealPath().resolve(version());
            ours &= makeOurs(versioned);
            Path lib = extract(loader.getResource(ROOT + dir + "/" + file), versioned.resolve(dir), file, ours);
            if (verbose()) System.err.println("fornax: " + name + " from " + dir + " natives, at " + lib);
            return Optional.of(lib);
        } catch (IOException e) {
            UnsatisfiedLinkError err = new UnsatisfiedLinkError("Fornax could not extract " + file + " (" + dir + ") to "
                    + cacheRoot() + " (" + e.getMessage() + "). Set -Dfornax.cache.dir=<dir> to extract it somewhere writable.");
            err.initCause(e);
            throw err;
        }
    }

    /** {@code <os>-<arch>} as natives jars name it: {@code linux-x86_64}, {@code macos-aarch64}, ... */
    static String platform(String osName, String osArch) {
        String n = osName.toLowerCase(Locale.ROOT);
        String os = n.contains("mac") || n.contains("darwin") ? "macos" : n.contains("win") ? "windows" : n.contains("linux") ? "linux" : n.replace(' ', '_');
        String a = osArch.toLowerCase(Locale.ROOT);
        String arch = switch (a) {
            case "amd64", "x86_64", "x64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            default -> a;
        };
        return os + "-" + arch;
    }

    /**
     * The directory under {@link #ROOT} to load {@code file} from, or null if no natives jar has it. A library built per
     * backend is chosen from those ({@link #choose}). One with a single build for every backend (ONNX Runtime's) is
     * under {@code <os>-<arch>/} with no backend, and is used whatever backend is asked for the others, but only when
     * there is no per-backend build of it.
     */
    static String directory(ClassLoader loader, String platform, String file, String requested) {
        List<String> available = available(loader, platform, file);
        if (!available.isEmpty()) return platform + "-" + choose(available, requested, file);
        return loader.getResource(ROOT + platform + "/" + file) != null ? platform : null;
    }

    /** The backends whose build of {@code file} is on the classpath for {@code platform}, in order of preference. */
    static List<String> available(ClassLoader loader, String platform, String file) {
        List<String> found = new ArrayList<>();
        for (String b : BACKENDS) if (loader.getResource(ROOT + platform + "-" + b + "/" + file) != null) found.add(b);
        return found;
    }

    /** The backend to load: {@code requested} if given (it must be available), else the most preferred. */
    static String choose(List<String> available, String requested, String file) {
        if (requested == null || requested.isBlank()) return available.getFirst();
        String r = requested.trim().toLowerCase(Locale.ROOT);
        if (!available.contains(r)) throw new UnsatisfiedLinkError("Fornax backend '" + r + "' was asked for (fornax.backend or FORNAX_BACKEND), but the natives on the classpath have "
                + file + " only for " + available + ". Add the fornax-natives jar for " + r + ", or ask for one of those.");
        return r;
    }

    /**
     * Copies {@code resource} to {@code dir/file}, unless the copy there already matches it. A copy matches when the
     * stamp written beside it ({@code file.stamp}: the jar entry's size and CRC) is the resource's. A copy or directory
     * that others could have written to is not one ({@link #makeOurs}). The copy is written to a temporary file and moved into place, so another JVM never sees a part-written library.
     */
    static Path extract(URL resource, Path dir, String file) throws IOException { return extract(resource, dir, file, true); }

    /** {@link #extract}; what is there already isn't kept unless the directories above were {@code ours}. */
    static Path extract(URL resource, Path dir, String file, boolean ours) throws IOException {
        URLConnection c = resource.openConnection();
        c.setUseCaches(false);
        String stamp = stamp(c);
        ours &= makeOurs(dir);
        dir = dir.toRealPath();   // what was checked: a link can be pointed elsewhere
        Path target = dir.resolve(file), stampFile = dir.resolve(file + ".stamp");
        if (ours && ours(target) && ours(stampFile) && Files.readString(stampFile).equals(stamp)) return target;
        Path tmp = Files.createTempFile(dir, file, ".part");
        try {
            try (InputStream in = c.getInputStream()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            move(tmp, target);
            Files.writeString(tmp, stamp);
            move(tmp, stampFile);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return target;
    }

    private static final Set<PosixFilePermission> OTHERS_WRITE = Set.of(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE);

    /**
     * Makes {@code dir} one that only this user (or root) can put a library in, as what is there is loaded: created
     * 0700, and one of this user's that others could write to is made theirs alone. True if it was so already: what is
     * in it can be trusted. Someone else's is refused.
     */
    static boolean makeOurs(Path dir) throws IOException {
        if (!dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createDirectories(dir);
            return true;   // Windows: %LOCALAPPDATA% is the user's alone
        }
        Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        // a link is its owner's to point elsewhere, so it must be as trusted as the directory it leads to
        for (Path p : List.of(dir, dir.toRealPath())) {
            String owner = Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS).owner().getName();
            if (!trusted(owner, me(dir))) throw new IOException(p + " belongs to " + owner + ", who could change the libraries Fornax loads from it");
        }
        // nor may others be able to put another directory in its place, or in that of one above it
        for (Path from : List.of(dir.toAbsolutePath().normalize(), dir.toRealPath()))
            for (Path p = from.getParent(); p != null; p = p.getParent())
                if (replaceable(p, me(dir))) throw new IOException(p + " can be changed by others, who could put their own directory in place of " + dir);
        var at = Files.readAttributes(dir, PosixFileAttributes.class);
        if (java.util.Collections.disjoint(at.permissions(), OTHERS_WRITE)) return true;
        var tighter = new HashSet<>(at.permissions());
        tighter.removeAll(OTHERS_WRITE);
        try {
            Files.setPosixFilePermissions(dir, tighter);
        } catch (IOException e) {
            throw new IOException(dir + " can be written to by others, who could change the libraries Fornax loads from it", e);
        }
        return false;
    }

    /** Whether {@code file} is there, a file rather than a link, and only this user's (or root's) to change. */
    private static boolean ours(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!file.getFileSystem().supportedFileAttributeViews().contains("posix")) return true;
        var at = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return trusted(at.owner().getName(), me(file.getParent())) && java.util.Collections.disjoint(at.permissions(), OTHERS_WRITE);
    }

    /**
     * Whether others can rename what is in this directory: it is theirs, or they may write to it and it isn't sticky. A
     * group of its owner's name isn't others: Fedora gives each user one, and with it a home whose directories the group
     * may write to.
     */
    static boolean replaceable(Path dir, String me) throws IOException {
        var at = Files.readAttributes(dir, PosixFileAttributes.class);
        boolean unix = dir.getFileSystem().supportedFileAttributeViews().contains("unix");
        if (!trusted(at.owner().getName(), me) && !(unix && systems(dir) && (int) Files.getAttribute(dir, "unix:uid") == 65534 && unmapped(uidMap()))) return true;
        boolean group = at.permissions().contains(PosixFilePermission.GROUP_WRITE) && !at.group().getName().equals(at.owner().getName());
        if (!group && !at.permissions().contains(PosixFilePermission.OTHERS_WRITE)) return false;
        return !unix || ((int) Files.getAttribute(dir, "unix:mode") & 01000) == 0;
    }

    /** The directories a system has, root's: below them, one may be anybody's. */
    private static final Set<String> SYSTEMS = Set.of("/", "/home", "/tmp", "/var", "/var/tmp", "/var/lib", "/usr", "/run", "/mnt", "/media", "/srv", "/opt");

    static boolean systems(Path dir) throws IOException { return SYSTEMS.contains(dir.toRealPath().toString()); }

    private static String uidMap() {
        try { return Files.readString(Path.of("/proc/self/uid_map")); } catch (IOException e) { return ""; }
    }

    /**
     * Whether 65534 stands for owners this process's user namespace (a rootless container's, a sandbox's) doesn't have,
     * the real root among them, rather than for a user of it: whether no line of its map covers that number.
     */
    static boolean unmapped(String uidMap) {
        if (uidMap.isBlank()) return false;
        for (String line : uidMap.strip().split("\\R")) {
            String[] f = line.strip().split("\\s+");
            try {
                long first = Long.parseLong(f[0]), count = Long.parseLong(f[2]);
                if (65534 >= first && 65534 < first + count) return false;
            } catch (RuntimeException e) { return false; }
        }
        return true;
    }

    /** This user's, or root's, who can do as they like anyway. */
    static boolean trusted(String owner, String me) { return owner.equals(me) || owner.equals("root"); }

    /** This process's user, as the file system names them: user.name may be set to anything, and the directory read-only. */
    private static String me(Path dir) throws IOException {
        for (Path in : new Path[] {dir, Path.of(System.getProperty("java.io.tmpdir"))}) {
            try {
                Path f = Files.createTempFile(in, "fornax", "");
                try { return Files.getOwner(f).getName(); } finally { Files.delete(f); }
            } catch (IOException e) { /* not writable: the next */ }
        }
        return ProcessHandle.current().info().user().orElse(System.getProperty("user.name"));
    }

    /** What identifies a resource's content without reading it: size and CRC in a jar, size and time in a directory. */
    private static String stamp(URLConnection c) throws IOException {
        if (c instanceof JarURLConnection jar) {
            JarEntry e = jar.getJarEntry();
            return e.getSize() + " " + Long.toHexString(e.getCrc());
        }
        return c.getContentLengthLong() + " " + c.getLastModified();
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Where libraries are extracted to, before the version and platform directories. */
    static Path cacheRoot() {
        String dir = setting("fornax.cache.dir", "FORNAX_CACHE_DIR");
        if (dir != null) return absolute("fornax.cache.dir (or FORNAX_CACHE_DIR)", dir);
        String home = System.getProperty("user.home");
        String os = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (os.startsWith("macos-")) return Path.of(home, "Library", "Caches", "fornax");
        if (os.startsWith("windows-")) {
            String local = System.getenv("LOCALAPPDATA");
            return local != null && !local.isBlank() ? Path.of(local, "fornax", "cache") : Path.of(home, "AppData", "Local", "fornax", "cache");
        }
        String xdg = System.getenv("XDG_CACHE_HOME");
        return xdg != null && !xdg.isBlank() && Path.of(xdg).isAbsolute() ? Path.of(xdg, "fornax") : Path.of(home, ".cache", "fornax");
    }

    private static Path absolute(String setting, String path) {
        Path p = Path.of(path);
        if (!p.isAbsolute()) throw new UnsatisfiedLinkError(setting + " is a relative path, " + path
                + ", and libraries are loaded from it: give its full path, such as " + p.toAbsolutePath() + ".");
        return p;
    }

    /** Fornax's version, from fornax-core's jar manifest ("dev" when run from classes, as in Fornax's own build). */
    static String version() {
        String v = BundledNatives.class.getPackage().getImplementationVersion();
        return v != null && !v.isBlank() ? v : "dev";
    }

    static String requestedBackend() { return setting("fornax.backend", "FORNAX_BACKEND"); }

    private static String setting(String property, String env) {
        String v = System.getProperty(property);
        if (v == null || v.isBlank()) v = System.getenv(env);
        return v == null || v.isBlank() ? null : v;
    }

    private static boolean verbose() {
        String v = System.getenv("FORNAX_VERBOSE");
        return v != null && !v.isBlank() && !v.equals("0");
    }

    private static ClassLoader loader() {
        ClassLoader l = Thread.currentThread().getContextClassLoader();
        if (l == null) l = BundledNatives.class.getClassLoader();
        return l != null ? l : ClassLoader.getSystemClassLoader();
    }
}
