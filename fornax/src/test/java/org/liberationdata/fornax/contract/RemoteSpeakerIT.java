package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.server.FornaxServer;

/** {@link SpeakerContract} on a Fornax4j Server in this process, through fornax-api's client. */
class RemoteSpeakerIT extends SpeakerContract {
    static FornaxServer server;
    static Fornax fornax;

    @BeforeAll
    static void start() throws Exception {
        Sides.assumeDownloaded(Sides.SPEECH);
        server = Sides.server(Sides.SPEECH);
        fornax = Sides.client(server);
    }

    @AfterAll
    static void stop() {
        if (fornax != null) fornax.close();
        if (server != null) server.close();
    }

    @Override Fornax fornax() { return fornax; }

    @Override String side() { return "remote"; }
}
