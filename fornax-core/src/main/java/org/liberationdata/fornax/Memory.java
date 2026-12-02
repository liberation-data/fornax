package org.liberationdata.fornax;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Whether a model fits in the memory there is, asked before its weights are read. It is an estimate of what will be
 * used and not a reservation: another program can take the memory a second later.
 *
 * <p>A guess never refuses. {@link Need#atLeast} is what can't be wrong (a language model's layers on the GPU), and only that makes
 * the answer {@link Answer#NEVER} or {@link Answer#NOT_NOW}. Where memory can't be read, or only in part, the answer
 * is {@link Answer#UNKNOWN}, or the room counted is the most it could be.
 */
final class Memory {
    private Memory() {}

    enum Answer {
        /** More than the machine has. */
        NEVER,
        /** More than is free now. */
        NOT_NOW,
        /** It may not fit, or leaves less than the reserve. */
        JUST,
        FITS,
        /** The memory can't be read here. */
        UNKNOWN
    }

    /**
     * What a load takes: the bytes it can't do without, the likely figure, guesses included, and about what of that is
     * wanted on the GPU (0 where that isn't known).
     */
    record Need(long atLeast, long likely, long onGpu) {
        Need {
            if (atLeast < 0 || likely < atLeast || onGpu < 0) throw new IllegalArgumentException("likely must be at least atLeast, and none negative");
        }

        Need(long atLeast, long likely) { this(atLeast, likely, 0); }
    }

    /**
     * What an engine could use: free now, and if nothing else ran; and, of what is free, what is had without squeezing
     * other programs. A Mac compresses theirs, so there much more is free than is free easily. limited: a cgroup's limit,
     * which may not count what a GPU maps, is why easily is no more. vram: what of it is graphics memory, null where
     * the GPU has only the system's.
     */
    record Room(long free, long total, long easily, boolean limited, Vram vram) {
        Room(long free, long total, long easily, boolean limited) { this(free, total, easily, limited, null); }
        Room(long free, long total, long easily) { this(free, total, easily, false); }
        Room(long free, long total) { this(free, total, free); }

        /** Kept free for the rest of the machine: an eighth of the system's memory, at least 2 GiB and at most 16 GiB. A card's isn't the rest's to use. */
        long reserve() { return Math.clamp((vram == null ? total : total - vram.total) / 8, 2L << 30, 16L << 30); }

        /** What of the reserve can be kept: it is of the system's memory, and no more than is had of that. */
        long kept() { return Math.min(reserve(), Math.max(0, vram == null ? easily : easily - vram.free)); }

        /** Whether it runs over the memory of the graphics cards themselves. It may run all the same, partly from the system's. */
        boolean overCards(Need need) { return vram != null && need.onGpu > vram.cardsFree; }
    }

    /**
     * Graphics memory, free and in all, which a room with cards counts in. cardsFree: what of it is free on cards with memory of their own, as
     * the layers of a model are spread over those and not over a GPU beside them that has the system's. kindRead: false
     * when a GPU counts as a card only because its kind couldn't be read.
     */
    record Vram(long free, long total, long cardsFree, boolean kindRead) {}

    static Answer answer(Need need, Optional<Room> room) {
        if (room.isEmpty()) return Answer.UNKNOWN;
        Room r = room.get();
        if (need.atLeast > r.total) return Answer.NEVER;
        if (need.atLeast > r.free) return Answer.NOT_NOW;
        // without cards, less free than the reserve is always a notice; with them, a model may be on the card alone
        if (need.likely > (r.vram == null ? r.easily - r.reserve() : r.easily - r.kept()) || r.overCards(need)) return Answer.JUST;
        return Answer.FITS;
    }

    /** The room on this machine for an engine, on its GPU or not. Read each time: what was freed is what the system says was. */
    static Optional<Room> room(boolean gpu) {
        return System.getProperty("os.name").startsWith("Mac") ? mac(Sysctl::read) : room(Path.of("/"), gpu);
    }

    /**
     * A Mac's, whose GPU has the system's memory. What Metal recommends a program keeps to (two thirds or three quarters
     * of it) isn't counted: it is advice, and a model may load past it.
     * @param sysctl a value by its name, or null when it can't be read
     */
    static Optional<Room> mac(Function<String, Long> sysctl) {
        Long total = sysctl.apply("hw.memsize"), level = sysctl.apply("kern.memorystatus_level"), page = sysctl.apply("hw.pagesize");
        Long unused = sysctl.apply("vm.page_free_count"), files = sysctl.apply("vm.page_pageable_external_count"),
                purgeable = sysctl.apply("vm.page_purgeable_count");
        // the level: the percentage that isn't wired down or holding what has been compressed
        if (total == null || total <= 0 || level == null || level < 0 || level > 100) return Optional.empty();
        long free = total / 100 * level;
        if (page == null || unused == null || files == null || purgeable == null) return Optional.of(new Room(free, total));
        return Optional.of(new Room(free, total, Math.min(free, (unused + files + purgeable) * page)));
    }

    /** macOS's sysctlbyname. Not java.management, which the desktop app's runtime needn't have. */
    private static final class Sysctl {
        private static final MethodHandle BY_NAME = Linker.nativeLinker().defaultLookup().find("sysctlbyname")
                .map(f -> Linker.nativeLinker().downcallHandle(f, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG)))
                .orElse(null);

        static Long read(String name) {
            if (BY_NAME == null) return null;
            try (Arena a = Arena.ofConfined()) {
                MemorySegment value = a.allocate(JAVA_LONG), size = a.allocate(JAVA_LONG);
                size.set(JAVA_LONG, 0, 8);
                int rc = (int) BY_NAME.invokeExact(NativeLibrary.cString(a, name), value, size, MemorySegment.NULL, 0L);
                if (rc != 0) return null;
                return switch ((int) size.get(JAVA_LONG, 0)) {
                    case 4 -> (long) value.get(JAVA_INT, 0);
                    case 8 -> value.get(JAVA_LONG, 0);
                    default -> null;
                };
            } catch (Throwable e) {
                return null;
            }
        }
    }

    /**
     * The same under {@code root}, as Linux has it (there is no {@code /proc/meminfo} elsewhere), and GPU memory only
     * amdgpu's: beside a GPU whose memory can't be read there is no telling.
     */
    static Optional<Room> room(Path root, boolean gpu) {
        Long available = meminfo(root, "MemAvailable"), total = meminfo(root, "MemTotal");
        if (available == null || total == null) return Optional.empty();
        // ZFS gives its cache up: had, but not easily. Swap isn't counted: it may be zram, which is memory itself.
        long most = Math.min(total, available + zfsCache(root));
        Room system = new Room(most, total, Math.min(most, available)), limited = inCgroup(root, system);
        if (!gpu) return Optional.of(limited);   // what a GPU maps needn't be charged to the cgroup: there it only makes a notice
        List<Card> cards = cards(root);
        // NVIDIA's driver needn't have a card in /sys (without nvidia-drm, as on a server)
        if (Files.exists(root.resolve("proc/driver/nvidia")) || cards.isEmpty() || cards.contains(null)) return Optional.empty();
        if (cards.stream().allMatch(c -> c.kind == Kind.SHARING)) {   // its own small part of memory, and system memory up to the driver's limit
            long own = 0, ownTotal = 0, mapped = 0, mappedTotal = 0;
            for (Card c : cards) {
                own += c.vramFree;
                ownTotal += c.vramTotal;
                mapped = Math.max(mapped, c.gttFree);
                mappedTotal = Math.max(mappedTotal, c.gttTotal);
            }
            long easily = Math.min(limited.easily, mapped);
            return Optional.of(new Room(own + Math.min(system.free, mapped), ownTotal + Math.min(system.total, mappedTotal),
                    own + easily, easily < Math.min(system.easily, mapped)));
        }
        // With memory of its own, what doesn't fit there can stay in the system's: the most it could be is both.
        long free = 0, all = 0, own = 0;
        for (Card c : cards) {
            free += c.vramFree;
            all += c.vramTotal;
            if (c.kind != Kind.SHARING) own += c.vramFree;
        }
        return Optional.of(new Room(system.free + free, system.total + all, limited.easily + free, limited.easily < system.easily,
                new Vram(free, all, own, cards.stream().noneMatch(c -> c.kind == Kind.UNREAD))));
    }

    private enum Kind { CARD, SHARING, UNREAD }

    private record Card(Kind kind, long vramFree, long vramTotal, long gttFree, long gttTotal) {}

    /** The GPUs; null for one whose memory can't be read. */
    private static List<Card> cards(Path root) {
        List<Card> out = new ArrayList<>();
        try (Stream<Path> all = Files.list(root.resolve("sys/class/drm"))) {
            for (Path p : all.filter(c -> c.getFileName().toString().matches("card\\d+")).sorted().toList()) out.add(card(p.resolve("device")));
        } catch (IOException | java.io.UncheckedIOException e) {
            return List.of();
        }
        return out;
    }

    private static Card card(Path dev) {
        Long vram = number(dev.resolve("mem_info_vram_total")), vramUsed = number(dev.resolve("mem_info_vram_used"));
        Long gtt = number(dev.resolve("mem_info_gtt_total")), gttUsed = number(dev.resolve("mem_info_gtt_used"));
        if (vram == null || vramUsed == null || gtt == null || gttUsed == null) return null;
        return new Card(kind(dev), Math.max(0, vram - vramUsed), vram, Math.max(0, gtt - gttUsed), gtt);
    }

    /**
     * Whether the GPU's memory is the system's, from the header of the driver's metrics: format 1 is a card's, 2 and 3 an
     * APU's. Unread, or of another format, it counts as a card, whose room is the larger.
     */
    private static Kind kind(Path dev) {
        try (var in = Files.newInputStream(dev.resolve("gpu_metrics"))) {
            byte[] header = in.readNBytes(4);   // the size, 2 bytes, then the format's and the content's revisions
            return header.length < 4 ? Kind.UNREAD : switch (header[2]) {
                case 1 -> Kind.CARD;
                case 2, 3 -> Kind.SHARING;
                default -> Kind.UNREAD;
            };
        } catch (IOException e) {
            return Kind.UNREAD;
        }
    }

    /** The room within the limits of this process's cgroup (v2) and those above it, as in a container. */
    private static Room inCgroup(Path root, Room room) {
        Path top = root.resolve("sys/fs/cgroup");
        String own = null;
        try {
            for (String line : Files.readAllLines(root.resolve("proc/self/cgroup"))) if (line.startsWith("0::/")) own = line.substring(4);
        } catch (IOException e) {
            return room;
        }
        if (own == null) return room;
        long free = room.free, total = room.total, easily = room.easily;
        Path group = top.resolve(own).normalize();
        if (!group.startsWith(top)) group = top;   // a path outside this namespace: the root is what we are in
        for (Path g = group; g.startsWith(top); g = g.getParent()) {
            Long max = number(g.resolve("memory.max")), used = number(g.resolve("memory.current"));   // "max" is no limit
            if (max == null) continue;
            total = Math.min(total, max);
            if (used == null) continue;
            long left = Math.max(0, max - used + reclaimable(g));
            free = Math.min(free, left);
            easily = Math.min(easily, left);
        }
        return new Room(Math.min(free, total), total, Math.min(easily, total));
    }

    /** The files' cache in a cgroup, which counts as used there and is given up when it is needed. */
    private static long reclaimable(Path group) {
        try {
            long n = 0;
            for (String line : Files.readAllLines(group.resolve("memory.stat")))
                if (line.startsWith("inactive_file ") || line.startsWith("active_file ")) n += Long.parseLong(line.substring(line.indexOf(' ') + 1).trim());
            return n;
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
    }

    /** What ZFS's cache (the ARC) can shrink by, which MemAvailable leaves out; 0 without ZFS. */
    private static long zfsCache(Path root) {
        long size = 0, least = 0;
        try {
            for (String line : Files.readAllLines(root.resolve("proc/spl/kstat/zfs/arcstats"))) {
                String[] f = line.trim().split("\\s+");   // name, type, data
                if (f.length != 3) continue;
                if (f[0].equals("size")) size = Long.parseLong(f[2]);
                else if (f[0].equals("c_min")) least = Long.parseLong(f[2]);
            }
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
        return Math.max(0, size - least);
    }

    private static Long meminfo(Path root, String name) {
        try {
            for (String line : Files.readAllLines(root.resolve("proc/meminfo")))
                if (line.startsWith(name + ":")) return Long.parseLong(line.replaceAll("\\D", "")) * 1024;
        } catch (IOException | NumberFormatException e) {
            return null;
        }
        return null;
    }

    private static Long number(Path p) {
        try { return Long.parseLong(Files.readString(p).trim()); } catch (IOException | NumberFormatException e) { return null; }
    }
}
