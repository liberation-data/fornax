package org.liberationdata.fornax.api;

import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/** A local provider for the tests, registered in META-INF/services: one chat model, {@code echo}. */
public final class FakeProvider implements LocalProvider {

    static final AtomicInteger closed = new AtomicInteger();
    static volatile RuntimeException closeFails;   // what close() throws, when a test sets it

    public static final class Factory implements LocalProvider.Factory {
        @Override public LocalProvider create(FornaxConfig config) { return new FakeProvider(); }
    }

    /** A factory whose provider can't be made, for a test that registers it after {@link Factory}. */
    public static final class Failing implements LocalProvider.Factory {
        @Override public LocalProvider create(FornaxConfig config) { throw new IllegalStateException("can't start"); }
    }

    @Override public Set<Capability> capabilities() { return Set.of(Capability.CHAT); }

    @Override public Model open(String id) { return id.equals("echo") ? new Echo() : null; }

    @Override public List<ModelInfo> models() { return List.of(new ModelInfo("echo", Set.of(Capability.CHAT))); }

    @Override public void close() {
        closed.incrementAndGet();
        if (closeFails != null) throw closeFails;
    }

    static final class Echo implements Chat {
        @Override public String id() { return "echo"; }

        @Override public Set<Capability> capabilities() { return Set.of(Capability.CHAT); }

        @Override public Reply chat(List<Message> messages) {
            return new Reply(messages.getLast().content(), "stop", 1, 1);
        }

        @Override public CompletableFuture<Reply> chatAsync(List<Message> messages) {
            return CompletableFuture.completedFuture(chat(messages));
        }
    }
}
