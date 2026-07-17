package com.rockthecode.ticketing.background;

import com.rockthecode.ticketing.metrics.Metrics;
import com.rockthecode.ticketing.service.WebhookDeliveryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The outbox's pulse: poll, deliver, sleep. Same visible-machinery philosophy as
 * {@link Sweeper} — one virtual thread you can read in one screen.
 */
public final class OutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxWorker.class);

    private final WebhookDeliveryService delivery;
    private final long pollIntervalMs;
    private final AtomicLong lastRunEpochMs = new AtomicLong(System.currentTimeMillis());

    private volatile boolean running;
    private Thread thread;

    public OutboxWorker(WebhookDeliveryService delivery, Metrics metrics, long pollIntervalMs) {
        this.delivery = delivery;
        this.pollIntervalMs = pollIntervalMs;
        metrics.gauge("worker_last_run_age_seconds",
                () -> (System.currentTimeMillis() - lastRunEpochMs.get()) / 1000, "worker", "outbox");
    }

    public void start() {
        running = true;
        thread = Thread.ofVirtual().name("outbox-worker").start(this::loop);
        log.info("outbox worker started: pollIntervalMs={}", pollIntervalMs);
    }

    private void loop() {
        while (running) {
            try {
                Thread.sleep(pollIntervalMs);
                runOnce();
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                log.error("outbox pass failed", e);
            }
        }
    }

    /** One drain pass, callable directly (tests, demos). */
    public int runOnce() {
        int delivered = delivery.deliverDueBatch();
        lastRunEpochMs.set(System.currentTimeMillis());
        return delivered;
    }

    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }
}
