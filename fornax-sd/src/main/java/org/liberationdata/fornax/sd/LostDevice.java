package org.liberationdata.fornax.sd;

import org.liberationdata.fornax.NativeLibrary;

import java.lang.foreign.FunctionDescriptor;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.JAVA_BOOLEAN;

/**
 * Whether libstable-diffusion's GPU device was lost: {@code fornax_compute_lost}, from Fornax's patch 0025 to its ggml.
 * The other engines' shims read it in C (native/fornax_failed.h); stable-diffusion.cpp has no shim, so its Java side does.
 *
 * <p>Once a device is found lost, ggml's waits, frees and synchronous copies on it return without doing anything, and a
 * read from it gives zeros: sd.cpp waits and copies from destructors, where a throw would end the process. A generation
 * may then return status 0 with an image or video of zeros, which only this flag tells. So a generation is checked when
 * it returns, and its result dropped, and a load is checked before it starts: nothing works on that device again until
 * the process restarts. The flag is the library's, never cleared.
 *
 * <p>A library without the symbol (one built before the patch, or a Metal build of an older one) is taken for one whose
 * device wasn't lost.
 */
final class LostDevice {
    /** The message, in 0025's own words, as the other engines give it (fornax_failed.h's LOST). */
    static final String MESSAGE =
            "ggml_vulkan: the GPU device was lost; restart the application (an isolation worker restarts itself)";

    /** fornax_compute_lost, () -> boolean; null when the library hasn't it. */
    private final MethodHandle flag;

    LostDevice(MethodHandle flag) { this.flag = flag; }

    static LostDevice bind(NativeLibrary lib) {
        return new LostDevice(lib.optionalFunction("fornax_compute_lost", FunctionDescriptor.of(JAVA_BOOLEAN)).orElse(null));
    }

    /** For a test: whether the library has the flag. */
    boolean bound() { return flag != null; }

    boolean lost() {
        if (flag == null) return false;
        try {
            return (boolean) flag.invokeExact();
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    /** @throws IllegalStateException with {@link #MESSAGE}, when the library's device was lost */
    void check() {
        if (lost()) throw new IllegalStateException(MESSAGE);
    }
}
