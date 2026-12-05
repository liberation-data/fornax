package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * One {@code Fornax}'s {@link LocalProvider.Shared}: what its providers share, one of each type, in the order made, so
 * it can be closed the other way round (what was made later may use what was made before).
 *
 * <p>Internal: it is public only so Fornax's own modules (and their tests, which make providers without a
 * {@code Fornax}) can share it, and may change in any release.
 */
public final class SharedState implements LocalProvider.Shared, AutoCloseable {
    private final Map<Class<?>, AutoCloseable> made = new LinkedHashMap<>();
    /** The types whose makers are running now: one that asks for its own type would make it again, without end. */
    private final Set<Class<?>> making = new HashSet<>();
    private boolean closed;

    /** Empty: {@link #get} makes each type the first time it is asked for. */
    public SharedState() {}

    /**
     * Held while {@code make} runs, so a type is made once; a maker may ask for another type it needs, but not for its
     * own, which is an {@link IllegalStateException} rather than a stack overflow.
     */
    @Override public synchronized <T extends AutoCloseable> T get(Class<T> type, Supplier<T> make) {
        Objects.requireNonNull(type, "type");
        if (closed) throw new IllegalStateException("this Fornax is closed");
        AutoCloseable known = made.get(type);
        if (known != null) return type.cast(known);
        if (!making.add(type)) throw new IllegalStateException("making " + type.getName() + " asks for " + type.getName() + " itself");
        T t;
        try { t = Objects.requireNonNull(make.get(), "make gave null"); }
        finally { making.remove(type); }
        made.put(type, type.cast(t));
        return t;
    }

    /**
     * Closes each, the last made first, past any that fails: the first failure is thrown, the rest suppressed in it.
     * Once closed, it makes nothing more.
     */
    @Override public void close() {
        List<AutoCloseable> all;
        synchronized (this) {
            if (closed) return;
            closed = true;
            all = new ArrayList<>(made.values());
            made.clear();
        }
        RuntimeException first = null;
        for (AutoCloseable c : all.reversed()) {
            try { c.close(); }
            catch (Exception e) {
                RuntimeException r = e instanceof RuntimeException re ? re : new IllegalStateException("closing " + c + " failed", e);
                if (first == null) first = r; else first.addSuppressed(r);
            }
        }
        if (first != null) throw first;
    }
}
