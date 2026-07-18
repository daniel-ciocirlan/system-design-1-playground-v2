package com.rockthecode.ticketing.metrics;

import com.rockthecode.ticketing.repository.BookingRepository;
import com.rockthecode.ticketing.repository.HoldRepository;
import com.rockthecode.ticketing.repository.OutboxRepository;
import org.jdbi.v3.core.Jdbi;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The system's queues are tables (outbox, holds, PENDING bookings), so their
 * depths are queries. These gauges are refreshed by the sweeper's tick — the
 * second clock reports on its own world — and the /metrics scrape only reads
 * the cached numbers.
 *
 * why not query at scrape time: /metrics must not borrow from the pool it
 * reports on. Under pool starvation a scrape-time query would queue behind the
 * very saturation you are trying to see — the dashboard goes blind at the exact
 * moment it matters.
 */
public final class QueueGauges {

    private final Jdbi jdbi;
    private final OutboxRepository outbox;
    private final HoldRepository holds;
    private final BookingRepository bookings;

    private final AtomicLong outboxPending = new AtomicLong();
    private final AtomicLong outboxDead = new AtomicLong();
    private final AtomicLong outboxOldestAgeSeconds = new AtomicLong();
    private final AtomicLong holdsActive = new AtomicLong();
    private final AtomicLong bookingsPending = new AtomicLong();
    private final AtomicLong replicationLagSeconds = new AtomicLong();

    public QueueGauges(Jdbi jdbi, OutboxRepository outbox, HoldRepository holds,
                       BookingRepository bookings, Metrics metrics) {
        this.jdbi = jdbi;
        this.outbox = outbox;
        this.holds = holds;
        this.bookings = bookings;

        metrics.describe("outbox_pending", "Undelivered webhook events waiting in the outbox");
        metrics.describe("outbox_dead", "Webhook events parked DEAD after exhausting their retry budget");
        metrics.describe("outbox_oldest_pending_age_seconds", "Age of the oldest undelivered outbox event");
        metrics.describe("holds_active", "Live holds currently owning inventory");
        metrics.describe("bookings_pending", "Bookings awaiting a payment outcome (unresolved money)");
        metrics.describe("replication_replay_lag_seconds",
                "How far behind the replica is replaying, as the primary sees it (0 = caught up or no replica)");
        metrics.gauge("outbox_pending", outboxPending::get);
        metrics.gauge("outbox_dead", outboxDead::get);
        metrics.gauge("outbox_oldest_pending_age_seconds", outboxOldestAgeSeconds::get);
        metrics.gauge("holds_active", holdsActive::get);
        metrics.gauge("bookings_pending", bookingsPending::get);
        metrics.gauge("replication_replay_lag_seconds", replicationLagSeconds::get);
    }

    /** One refresh pass: a handful of count queries, on the sweeper's clock. */
    public void refresh() {
        jdbi.useHandle(handle -> {
            OutboxRepository.Stats stats = outbox.stats(handle);
            outboxPending.set(stats.pending());
            outboxDead.set(stats.dead());
            outboxOldestAgeSeconds.set(stats.oldestPendingAgeSeconds());
            holdsActive.set(holds.countActive(handle));
            bookingsPending.set(bookings.countPending(handle));
            // asked of the PRIMARY (pg_stat_replication) — the party that knows how
            // far each follower has replayed; zero rows (no replica) reads as 0
            replicationLagSeconds.set(handle.createQuery(
                            "select coalesce(max(extract(epoch from replay_lag)), 0)::bigint from pg_stat_replication")
                    .mapTo(Long.class).one());
        });
    }
}
