package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SilenceTest {
    private long now = -50;   // nanoTime may be negative
    private final Silence s = new Silence(() -> now);

    private long after(long n) { now += n; return s.nanos(); }

    @Test void timePassesWhileNothingIsHeard() {
        assertEquals(10, after(10));
        s.heard();
        assertEquals(0, s.nanos());
        assertEquals(7, after(7));
    }

    @Test void aCopyDoesntCount() {
        assertEquals(10, after(10));
        s.begin();
        assertEquals(10, after(1000), "while it goes on");
        s.end();
        assertEquals(10, s.nanos());
        assertEquals(15, after(5), "nor does it make up for what was before");
    }

    @Test void whatIsBetweenCopiesCounts() {
        for (int i = 0; i < 10; i++) { after(3); s.begin(); after(100); s.end(); }
        assertEquals(30, s.nanos());
    }

    @Test void heardWithinACopyStartsAgain() {
        s.begin();
        after(100);
        s.heard();
        assertEquals(0, after(40));
        s.end();
        assertEquals(6, after(6));
    }

    @Test void heardBetweenCopiesStartsAgain() {
        s.begin(); after(100); s.end();
        s.heard();
        assertEquals(8, after(8));
    }
}
