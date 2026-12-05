package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.liberationdata.fornax.api.Fornax;

/** {@link ChatContract} in-process: fornax-llama's provider, through {@code Fornax.open()}. */
class InProcessChatIT extends ChatContract {
    static Fornax fornax;

    @BeforeAll
    static void open() {
        Sides.assumeDownloaded(Sides.CHAT);
        fornax = Sides.inProcess();
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    @Override Fornax fornax() { return fornax; }
}
