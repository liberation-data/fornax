package org.liberationdata.fornax;

import java.util.function.LongSupplier;

/**
 * How long a worker has been silent, not counting the time this side was busy copying what is to be sent: no ping
 * goes to the worker meanwhile, so a healthy one with nothing to say would be taken for one that has stopped. The worker's
 * own time, reading or writing, counts.
 */
final class Silence {
    private final LongSupplier clock;
    private long heard, busySince, busy;   // busy: what there was of it since the worker was heard, but for what goes on
    private boolean working;

    Silence(LongSupplier clock) {
        this.clock = clock;
        heard = clock.getAsLong();
    }

    /** The worker said something. */
    synchronized void heard() {
        heard = clock.getAsLong();
        busySince = heard;
        busy = 0;
    }

    /** A copy begins. One thread makes them, one after another. */
    synchronized void begin() {
        busySince = clock.getAsLong();
        working = true;
    }

    synchronized void end() {
        busy += clock.getAsLong() - busySince;
        working = false;
    }

    synchronized long nanos() {
        long now = clock.getAsLong();
        return now - heard - busy - (working ? now - busySince : 0);
    }
}
