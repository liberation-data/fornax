package org.liberationdata.fornax.api;

import java.util.Set;

/** A model {@link Fornax#models} lists: its name and its traits where it would run. */
public record ModelInfo(String id, Set<Capability> capabilities) {
    public ModelInfo {
        capabilities = Set.copyOf(capabilities);
    }
}
