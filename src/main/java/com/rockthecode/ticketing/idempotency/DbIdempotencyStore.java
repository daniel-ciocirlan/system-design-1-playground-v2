package com.rockthecode.ticketing.idempotency;

import org.jdbi.v3.core.Handle;

import java.util.Optional;

/**
 * The durable store. tryClaim is a plain INSERT .. ON CONFLICT DO NOTHING, which
 * buys three properties at once:
 *
 *   1. atomic claim — the unique index picks exactly one winner, same mechanism
 *      as the seat double-sell fix;
 *   2. concurrent duplicates WAIT — a second insert of the same key blocks until
 *      the winner's transaction commits or rolls back, then sees the truth;
 *   3. transactional release — the claim is the first statement of the booking's
 *      claim transaction, so a rolled-back claim frees the key for free.
 */
public final class DbIdempotencyStore implements IdempotencyStore {

    @Override
    public boolean tryClaim(Handle handle, String key, long customerId, String requestHash) {
        int inserted = handle.createUpdate("""
                        insert into idempotency_keys (key, customer_id, request_hash)
                        values (:key, :customerId, :requestHash)
                        on conflict (key) do nothing
                        """)
                .bind("key", key)
                .bind("customerId", customerId)
                .bind("requestHash", requestHash)
                .execute();
        return inserted == 1;
    }

    @Override
    public Optional<Record> find(Handle handle, String key) {
        return handle.createQuery("""
                        select request_hash, status_code, response_body, booking_id
                        from idempotency_keys where key = :key
                        """)
                .bind("key", key)
                .map((rs, ctx) -> new Record(
                        rs.getString("request_hash"),
                        rs.getObject("status_code", Integer.class),
                        rs.getString("response_body"),
                        rs.getObject("booking_id", Long.class)))
                .findOne();
    }

    @Override
    public void storeResponse(Handle handle, String key, int statusCode, String responseBody, long bookingId) {
        handle.createUpdate("""
                        update idempotency_keys
                        set status_code = :status, response_body = :body, booking_id = :bookingId
                        where key = :key
                        """)
                .bind("status", statusCode)
                .bind("body", responseBody)
                .bind("bookingId", bookingId)
                .bind("key", key)
                .execute();
    }

    @Override
    public void recordBooking(Handle handle, String key, long bookingId) {
        handle.createUpdate("update idempotency_keys set booking_id = :bookingId where key = :key")
                .bind("bookingId", bookingId)
                .bind("key", key)
                .execute();
    }

    @Override
    public Optional<String> keyForBooking(Handle handle, long bookingId) {
        return handle.createQuery("select key from idempotency_keys where booking_id = :bookingId")
                .bind("bookingId", bookingId)
                .mapTo(String.class)
                .findOne();
    }

    @Override
    public void release(Handle handle, String key) {
        handle.createUpdate("delete from idempotency_keys where key = :key")
                .bind("key", key)
                .execute();
    }
}
