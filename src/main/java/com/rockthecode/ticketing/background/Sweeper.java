package com.rockthecode.ticketing.background;

import com.rockthecode.ticketing.auth.SessionStore;
import com.rockthecode.ticketing.metrics.Metrics;
import com.rockthecode.ticketing.metrics.QueueGauges;
import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.HoldService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;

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
    private final SessionStore sessions;
    private final Metrics metrics;
    private final QueueGauges queueGauges;
    private final long intervalMs;
    private final long reconcileAfterMs;
    private final int batchSize;

    // liveness as data: a growing age means this loop stopped ticking — the one
    // failure mode of background work that logs can only show as silence
    private final AtomicLong lastRunEpochMs = new AtomicLong(System.currentTimeMillis());

    private volatile boolean running;
    private Thread thread;

    public Sweeper(HoldService holds, BookingService bookings, SessionStore sessions,
                   Metrics metrics, QueueGauges queueGauges,
                   long intervalMs, long reconcileAfterMs, int batchSize) {
        this.holds = holds;
        this.bookings = bookings;
        this.sessions = sessions;
        this.metrics = metrics;
        this.queueGauges = queueGauges;
        this.intervalMs = intervalMs;
        this.reconcileAfterMs = reconcileAfterMs;
        this.batchSize = batchSize;
        metrics.describe("worker_last_run_age_seconds", "Seconds since a background loop last completed a pass");
        metrics.gauge("worker_last_run_age_seconds",
                () -> (System.currentTimeMillis() - lastRunEpochMs.get()) / 1000, "worker", "sweeper");
        metrics.describe("sweeper_holds_expired_total", "Abandoned holds released by the sweeper");
        metrics.describe("sweeper_bookings_reconciled_total", "Stale PENDING bookings settled against the gateway ledger");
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
        // system-initiated work gets its own trace id: anything this pass touches
        // (reconciled bookings, their webhooks) is greppable back to THIS pass
        org.slf4j.MDC.put("correlationId", "sweep-" + Long.toHexString(System.nanoTime()));
        try {
            int expired = holds.sweepExpired();
            int reconciled = bookings.reconcilePending(reconcileAfterMs, batchSize);
            int sessionsGone = sessions.sweepExpired();
            if (expired > 0 || reconciled > 0 || sessionsGone > 0) {
                log.info("sweep pass: {} hold(s) expired, {} pending booking(s) reconciled, {} session(s) expired",
                        expired, reconciled, sessionsGone);
            }
            metrics.add("sweeper_holds_expired_total", expired);
            metrics.add("sweeper_bookings_reconciled_total", reconciled);
            // queue depths refresh on this clock, not on /metrics scrapes (see QueueGauges)
            queueGauges.refresh();
            lastRunEpochMs.set(System.currentTimeMillis());
        } finally {
            org.slf4j.MDC.remove("correlationId");
        }
    }

    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }
}
