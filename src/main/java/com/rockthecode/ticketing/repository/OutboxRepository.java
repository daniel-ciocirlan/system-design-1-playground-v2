package com.rockthecode.ticketing.repository;

import org.jdbi.v3.core.Handle;

import java.util.List;

/** SQL only; executes against the handle it is given. */
public final class OutboxRepository {

    /** One claimed delivery: the event plus where (and how, signed) it goes. */
    public record Delivery(long id, String eventType, String payload, int attempts,
                           String url, String secret) {}

    /**
     * Fan-out at write time: one outbox row per registered webhook, inserted in the
     * CALLER'S transaction — that is the entire outbox pattern in one statement.
     */
    public int insertForAllWebhooks(Handle handle, String eventType, String payload) {
        return handle.createUpdate("""
                        insert into outbox (event_type, payload, webhook_id)
                        select :eventType, :payload, id from partner_webhooks
                        """)
                .bind("eventType", eventType)
                .bind("payload", payload)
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
                            returning id, event_type, payload, attempts, webhook_id
                        )
                        select c.id, c.event_type, c.payload, c.attempts, w.url, w.secret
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
                        rs.getString("secret")))
                .list();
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
