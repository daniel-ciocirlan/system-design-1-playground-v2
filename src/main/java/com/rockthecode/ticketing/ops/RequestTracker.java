package com.rockthecode.ticketing.ops;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts in-flight requests and carries the "we are shutting down" flag.
 * The graceful-shutdown sequence in App uses this to drain: flip draining on
 * (new work gets 503, readiness goes red), then wait for the count to hit zero
 * before stopping the server and closing the pool.
 */
public final class RequestTracker {

    private final AtomicLong inFlight = new AtomicLong();
    private volatile boolean draining = false;

    public void begin() {
        inFlight.incrementAndGet();
    }

    public void end() {
        inFlight.decrementAndGet();
    }

    public long inFlight() {
        return inFlight.get();
    }

    public boolean isDraining() {
        return draining;
    }

    public void startDraining() {
        draining = true;
    }

    /** Blocks until no requests are in flight, or the timeout passes. Returns true if drained. */
    public boolean awaitQuiescence(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (inFlight.get() > 0) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return inFlight.get() == 0;
            }
        }
        return true;
    }
}
