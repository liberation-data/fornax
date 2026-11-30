package org.liberationdata.fornax;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Whether a model fits in the memory there is, asked before its weights are read. It is an estimate of what will be
 * used and not a reservation: another program can take the memory a second later.
 *
 * <p>A guess never refuses. {@link Need#atLeast} is what can't be wrong (file sizes, the KV cache), and only that makes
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

    /** What a load takes: the bytes it can't do without, and the likely figure, guesses included. */
    record Need(long atLeast, long likely) {
        Need {
            if (atLeast < 0 || likely < atLeast) throw new IllegalArgumentException("likely must be at least atLeast, and neither negative");
        }
    }

    /** What an engine could use: free now, and if nothing else ran. */
    record Room(long free, long total) {
        /** Kept free for the rest of the machine: an eighth, at least 2 GB and at most 16. */
        long reserve() { return Math.clamp(total / 8, 2L << 30, 16L << 30); }
    }

    static Answer answer(Need need, Optional<Room> room) {
        if (room.isEmpty()) return Answer.UNKNOWN;
        Room r = room.get();
        if (need.atLeast > r.total) return Answer.NEVER;
        if (need.atLeast > r.free) return Answer.NOT_NOW;
        return need.likely > r.free - r.reserve() ? Answer.JUST : Answer.FITS;
    }

    /** The room on this machine for an engine, on its GPU or not. Read each time: what was freed is what the system says was. */
    static Optional<Room> room(boolean gpu) { return room(Path.of("/"), gpu); }

    /**
     * The same under {@code root}. Linux only so far (no {@code /proc/meminfo} elsewhere), and GPU memory only
     * amdgpu's: beside a GPU whose memory can't be read there is no telling.
     */
    static Optional<Room> room(Path root, boolean gpu) {
        Long available = meminfo(root, "MemAvailable"), total = meminfo(root, "MemTotal");
        if (available == null || total == null) return Optional.empty();
        Room system = inCgroup(root, new Room(available, total));
        if (!gpu) return Optional.of(system);
        List<Card> cards = cards(root);
        if (cards.isEmpty() || cards.contains(null)) return Optional.empty();
        if (cards.stream().allMatch(c -> c.sharing)) {   // its own small part of memory, and system memory up to the driver's limit
            long own = 0, ownTotal = 0, mapped = 0, mappedTotal = 0;
            for (Card c : cards) {
                own += c.vramFree;
                ownTotal += c.vramTotal;
                mapped = Math.max(mapped, c.gttFree);
                mappedTotal = Math.max(mappedTotal, c.gttTotal);
            }
            return Optional.of(new Room(own + Math.min(system.free, mapped), ownTotal + Math.min(system.total, mappedTotal)));
        }
        // With memory of its own, what doesn't fit there can stay in the system's: the most it could be is both.
        long free = system.free, all = system.total;
        for (Card c : cards) {
            free += c.vramFree;
            all += c.vramTotal;
        }
        return Optional.of(new Room(free, all));
    }

    private record Card(boolean sharing, long vramFree, long vramTotal, long gttFree, long gttTotal) {}

    /** The GPUs; null for one whose memory can't be read. */
    private static List<Card> cards(Path root) {
        List<Card> out = new ArrayList<>();
        try (Stream<Path> all = Files.list(root.resolve("sys/class/drm"))) {
            for (Path p : all.filter(c -> c.getFileName().toString().matches("card\\d+")).sorted().toList()) out.add(card(p.resolve("device")));
        } catch (IOException e) {
            return List.of();
        }
        return out;
    }

    private static Card card(Path dev) {
        Long vram = number(dev.resolve("mem_info_vram_total")), vramUsed = number(dev.resolve("mem_info_vram_used"));
        Long gtt = number(dev.resolve("mem_info_gtt_total")), gttUsed = number(dev.resolve("mem_info_gtt_used"));
        if (vram == null || vramUsed == null || gtt == null || gttUsed == null) return null;
        return new Card(sharing(dev), Math.max(0, vram - vramUsed), vram, Math.max(0, gtt - gttUsed), gtt);
    }

    /**
     * Whether the GPU's memory is the system's, from the header of the driver's metrics: format 1 is a card's, 2 and 3 an
     * APU's. Unread, it counts as a card, whose room is the larger.
     */
    private static boolean sharing(Path dev) {
        try (var in = Files.newInputStream(dev.resolve("gpu_metrics"))) {
            byte[] header = in.readNBytes(4);   // the size, 2 bytes, then the format's and the content's revisions
            return header.length == 4 && (header[2] == 2 || header[2] == 3);
        } catch (IOException e) {
            return false;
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
        long free = room.free, total = room.total;
        Path group = top.resolve(own).normalize();
        if (!group.startsWith(top)) group = top;   // a path outside this namespace: the root is what we are in
        for (Path g = group; g.startsWith(top); g = g.getParent()) {
            Long max = number(g.resolve("memory.max")), used = number(g.resolve("memory.current"));   // "max" is no limit
            if (max == null) continue;
            total = Math.min(total, max);
            if (used != null) free = Math.min(free, Math.max(0, max - used + reclaimable(g)));
        }
        return new Room(Math.min(free, total), total);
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
