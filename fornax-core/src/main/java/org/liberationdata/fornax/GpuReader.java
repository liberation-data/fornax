package org.liberationdata.fornax;

import java.util.List;
import java.util.Optional;

/**
 * Reads GPU memory, one implementation for each kind: {@link AmdGpus} (amdgpu's sysfs, on Linux), {@link #UNIFIED}
 * (the GPU's memory is the system's, as on a Mac), or {@link #UNKNOWN} (NVIDIA's, until NVML is read, and the rest).
 * {@link MemoryReader} picks one at start; a test gives a made-up one.
 */
interface GpuReader {
    /** The room for an engine on the GPU, from the system's, read each time; empty where it can't be told. */
    Optional<Memory.Room> room(SystemReader.Reading system);

    /** Each GPU's own counters, where its driver gives them: every process's use, not this one's. Empty elsewhere. */
    List<MemoryReader.GpuCounters> counters();

    /** How far {@link #room}'s free figure can be trusted, beside the system reader's own. */
    Memory.Trust trust();

    /**
     * A GPU whose memory is the system's, with no limit of its own to read: a Mac's. What it can have is what this
     * process can. An AMD APU isn't one of these: its driver's limit (GTT) holds it, which {@link AmdGpus} reads.
     */
    GpuReader UNIFIED = new GpuReader() {
        @Override public Optional<Memory.Room> room(SystemReader.Reading system) { return Optional.of(system.limited()); }
        @Override public List<MemoryReader.GpuCounters> counters() { return List.of(); }
        @Override public Memory.Trust trust() { return Memory.Trust.FIRM; }
        @Override public String toString() { return "unified"; }
    };

    /** A GPU whose memory can't be read: an engine on it can't be checked. */
    GpuReader UNKNOWN = new GpuReader() {
        @Override public Optional<Memory.Room> room(SystemReader.Reading system) { return Optional.empty(); }
        @Override public List<MemoryReader.GpuCounters> counters() { return List.of(); }
        @Override public Memory.Trust trust() { return Memory.Trust.FIRM; }
        @Override public String toString() { return "unknown"; }
    };
}
