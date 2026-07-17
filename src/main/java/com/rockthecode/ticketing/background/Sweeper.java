package com.rockthecode.ticketing.background;

import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.HoldService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The system's second clock. Requests answer on request time; this loop owns the
 * truths that only become true LATER: holds expire, and PENDING bookings get their
 * charge outcome settled against the gateway's ledger (reconciliation).
 *
 * Deliberately visible machinery: one virtual thread, a sleep, two service calls.
 * No quartz, no scheduler framework — when a student asks "what runs in the
 * background?", the answer is this file, top to bottom.
 */
public final class Sweeper {

    private static final Logger log = LoggerFactory.getLogger(Sweeper.class);

    private final HoldService holds;
    private final BookingService bookings;
    private final long intervalMs;
    private final long reconcileAfterMs;
    private final int batchSize;

    private volatile boolean running;
    private Thread thread;

    public Sweeper(HoldService holds, BookingService bookings,
                   long intervalMs, long reconcileAfterMs, int batchSize) {
        this.holds = holds;
        this.bookings = bookings;
        this.intervalMs = intervalMs;
        this.reconcileAfterMs = reconcileAfterMs;
        this.batchSize = batchSize;
    }

    public void start() {
        running = true;
        thread = Thread.ofVirtual().name("sweeper").start(this::loop);
        log.info("sweeper started: intervalMs={}, reconcileAfterMs={}, batchSize={}",
                intervalMs, reconcileAfterMs, batchSize);
    }

    private void loop() {
        while (running) {
            try {
                Thread.sleep(intervalMs);
                runOnce();
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                // a failed pass must never kill the loop — next tick tries again
                log.error("sweep pass failed", e);
            }
        }
    }

    /** One full pass, callable directly (tests, demos) — no timers involved. */
    public void runOnce() {
        int expired = holds.sweepExpired();
        int reconciled = bookings.reconcilePending(reconcileAfterMs, batchSize);
        if (expired > 0 || reconciled > 0) {
            log.info("sweep pass: {} hold(s) expired, {} pending booking(s) reconciled", expired, reconciled);
        }
    }

    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }
}
