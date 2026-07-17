package com.rockthecode.ticketing.repository;

import org.jdbi.v3.core.Handle;

import java.util.List;

/** SQL only; executes against the handle it is given. */
public final class OutboxRepository {

    /** One claimed delivery: the event plus where (and how, signed) it goes — and whose trace it belongs to. */
    public record Delivery(long id, String eventType, String payload, int attempts,
                           String url, String secret, String correlationId) {}

    /**
     * Fan-out at write time: one outbox row per registered webhook, inserted in the
     * CALLER'S transaction — that is the entire outbox pattern in one statement.
     * The correlation id rides along so the eventual delivery can join its trace.
     */
    public int insertForAllWebhooks(Handle handle, String eventType, String payload, String correlationId) {
        return handle.createUpdate("""
                        insert into outbox (event_type, payload, webhook_id, correlation_id)
                        select :eventType, :payload, id, :correlationId from partner_webhooks
                        """)
                .bind("eventType", eventType)
                .bind("payload", payload)
                .bind("correlationId", correlationId)
                .execute();
    }

    /**
     * Claim due rows with a LEASE: attempts+1 and next_attempt_at pushed out, so a
     * worker that dies mid-delivery loses nothing — the rows come due again. SKIP
     * LOCKED lets several workers (future instances) claim disjoint batches.
     * Consequence: delivery is AT-LEAST-once; consumers dedupe on the delivery id.
     */
    public List<Delivery> claimDue(Handle handle, int batch, long leaseSeconds) {
        return handle.createQuery("""
                        with due as (
                            select id from outbox
                            where status = 'PENDING' and next_attempt_at <= now()
                            order by next_attempt_at
                            limit :batch
                            for update skip locked
                        ), claimed as (
                            update outbox
                            set attempts = attempts + 1,
                                next_attempt_at = now() + make_interval(secs => :lease)
                            where id in (select id from due)
                            returning id, event_type, payload, attempts, webhook_id, correlation_id
                        )
                        select c.id, c.event_type, c.payload, c.attempts, c.correlation_id, w.url, w.secret
                        from claimed c
                        join partner_webhooks w on w.id = c.webhook_id
                        order by c.id
                        """)
                .bind("batch", batch)
                .bind("lease", leaseSeconds)
                .map((rs, ctx) -> new Delivery(
                        rs.getLong("id"),
                        rs.getString("event_type"),
                        rs.getString("payload"),
                        rs.getInt("attempts"),
                        rs.getString("url"),
                        rs.getString("secret"),
                        rs.getString("correlation_id")))
                .list();
    }

    /** Queue health in one query: depth, dead count, and how stale the head is. */
    public record Stats(long pending, long dead, long oldestPendingAgeSeconds) {}

    public Stats stats(Handle handle) {
        return handle.createQuery("""
                        select count(*) filter (where status = 'PENDING') as pending,
                               count(*) filter (where status = 'DEAD') as dead,
                               coalesce(round(extract(epoch from
                                   now() - min(created_at) filter (where status = 'PENDING'))), 0) as oldest_age
                        from outbox
                        """)
                .map((rs, ctx) -> new Stats(rs.getLong("pending"), rs.getLong("dead"), rs.getLong("oldest_age")))
                .one();
    }

    public void markDelivered(Handle handle, long id) {
        handle.createUpdate("update outbox set status = 'DELIVERED' where id = :id")
                .bind("id", id).execute();
    }

    /** Failure: back off exponentially, or give up (DEAD) past the attempt budget. */
    public void recordFailure(Handle handle, long id, long retryInMs, boolean dead) {
        if (dead) {
            handle.createUpdate("update outbox set status = 'DEAD' where id = :id")
                    .bind("id", id).execute();
        } else {
            handle.createUpdate("""
                            update outbox
                            set next_attempt_at = now() + make_interval(secs => :seconds)
                            where id = :id
                            """)
                    .bind("seconds", retryInMs / 1000.0)
                    .bind("id", id)
                    .execute();
        }
    }
}
