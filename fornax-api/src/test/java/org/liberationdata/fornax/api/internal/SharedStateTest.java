package org.liberationdata.fornax.api.internal;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class SharedStateTest {
    final List<String> closed = new ArrayList<>();

    final class A implements AutoCloseable {
        @Override public void close() { closed.add("A"); }
    }

    final class B implements AutoCloseable {
        final A a;

        B(A a) { this.a = a; }

        @Override public void close() throws IOException {
            closed.add("B");
            throw new IOException("B won't close");
        }
    }

    @Test
    void makesEachTypeOnce() {
        var s = new SharedState();
        var made = new AtomicInteger();
        A a = s.get(A.class, () -> { made.incrementAndGet(); return new A(); });
        assertSame(a, s.get(A.class, () -> { made.incrementAndGet(); return new A(); }));
        assertEquals(1, made.get());
    }

    @Test
    void closesTheLastMadeFirstPastOneThatFails() {
        var s = new SharedState();
        B b = s.get(B.class, () -> new B(s.get(A.class, A::new)));   // a maker may ask for what it needs
        assertSame(b.a, s.get(A.class, A::new));
        var e = assertThrows(IllegalStateException.class, s::close);
        assertEquals("B won't close", e.getCause().getMessage());
        assertEquals(List.of("B", "A"), closed, "A was made first, inside B's maker");
        s.close();   // again: nothing more
        assertEquals(List.of("B", "A"), closed);
        assertThrows(IllegalStateException.class, () -> s.get(A.class, A::new));
    }

    @Test
    void aMakerThatAsksForItsOwnTypeIsRefusedNotRecursedInto() {
        var s = new SharedState();
        var maker = new AtomicReference<Supplier<A>>();
        maker.set(() -> s.get(A.class, maker.get()));   // a stack overflow, unchecked
        var e = assertThrows(IllegalStateException.class, () -> s.get(A.class, maker.get()));
        assertTrue(e.getMessage().contains("itself"), e.getMessage());
        assertNotNull(s.get(A.class, A::new), "and it can be made after");
    }

    @Test
    void aMakerThatFailsLeavesNothingMade() {
        var s = new SharedState();
        assertThrows(IllegalArgumentException.class, () -> s.get(A.class, () -> { throw new IllegalArgumentException("no"); }));
        A a = s.get(A.class, A::new);
        assertNotNull(a);
        assertThrows(NullPointerException.class, () -> s.get(B.class, () -> null));
    }

    /** A server's runtime, put in before the providers are made: they get it, and it closes with the rest. */
    @Test
    void stateMadeElsewhereIsGivenToWhoeverAsksAndClosedWithTheRest() {
        var s = new SharedState();
        A a = new A();
        s.put(A.class, a);
        assertSame(a, s.get(A.class, () -> { throw new AssertionError("made again"); }));
        s.close();
        assertEquals(List.of("A"), closed);
        assertThrows(IllegalStateException.class, () -> s.put(A.class, new A()), "closed");
    }

    /** Put after a provider made its own, it would be ignored: refused instead, whether made already or being made. */
    @Test
    void puttingWhatIsHereAlreadyIsRefused() {
        var s = new SharedState();
        A first = s.get(A.class, A::new);
        var e = assertThrows(IllegalStateException.class, () -> s.put(A.class, new A()));
        assertTrue(e.getMessage().contains("here already"), e.getMessage());
        assertSame(first, s.get(A.class, A::new));
        assertThrows(IllegalStateException.class, () -> s.get(B.class, () -> { s.put(B.class, new B(first)); return new B(first); }),
                "put while its maker runs");
    }
}
