package com.rockthecode.ticketing.idempotency;

import org.jdbi.v3.core.Handle;

import java.util.Optional;

/**
 * Where "has this intent already run?" is remembered. Two implementations behind
 * the {@code idempotency.store} config flag:
 *
 *   db      the idempotency_keys table — claims join the booking transaction and
 *           survive restarts (default)
 *   memory  a map in this process — same single-instance semantics, zero schema
 *
 * The {@link Handle} parameters let the db implementation participate in the
 * service-owned transactions; the memory implementation ignores them — an
 * asymmetry with consequences the course collects later.
 */
public interface IdempotencyStore {

    /** One committed attempt's state: in flight while statusCode is null. */
    record Record(String requestHash, Integer statusCode, String responseBody, Long bookingId) {
        public boolean completed() {
            return statusCode != null;
        }
    }

    /**
     * Claim the key for this request, as part of the caller's claim transaction.
     * True = claimed, caller executes the intent. False = the key already exists
     * (a completed response, an in-flight duplicate, or a reused key — the caller
     * reads {@link #find} to tell which).
     */
    boolean tryClaim(Handle handle, String key, long customerId, String requestHash);

    /** The key's current committed state, if any. */
    Optional<Record> find(Handle handle, String key);

    /** The intent completed: store the response to replay to every retry, verbatim. */
    void storeResponse(Handle handle, String key, int statusCode, String responseBody, long bookingId);

    /** Links the claimed key to the booking its claim transaction created — the
     *  reconciler's way back from a stuck PENDING booking to the key holding it. */
    void recordBooking(Handle handle, String key, long bookingId);

    /** The key attached to a booking, if any. */
    Optional<String> keyForBooking(Handle handle, long bookingId);

    /**
     * The attempt terminally failed with no money moved — free the key so a retry
     * is a fresh attempt. For the db store a rolled-back claim releases itself;
     * the memory store must be released EXPLICITLY on every failure path, because
     * a map does not participate in transactions.
     */
    void release(Handle handle, String key);
}
