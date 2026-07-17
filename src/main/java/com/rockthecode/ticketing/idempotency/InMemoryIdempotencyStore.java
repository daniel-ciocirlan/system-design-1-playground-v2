package com.rockthecode.ticketing.idempotency;

import org.jdbi.v3.core.Handle;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The tempting implementation: a map. No schema, no extra write per booking, and
 * on one instance it is *correct* — putIfAbsent picks exactly one winner, replays
 * work, the tests pass.
 *
 * It ignores every Handle it is given: claims neither join the booking transaction
 * nor survive the process. The service must release it explicitly on failure
 * paths, and a restart forgets every stored response.
 */
public final class InMemoryIdempotencyStore implements IdempotencyStore {

    private final ConcurrentHashMap<String, Record> records = new ConcurrentHashMap<>();

    @Override
    public boolean tryClaim(Handle ignored, String key, long customerId, String requestHash) {
        return records.putIfAbsent(key, new Record(requestHash, null, null, null)) == null;
    }

    @Override
    public Optional<Record> find(Handle ignored, String key) {
        return Optional.ofNullable(records.get(key));
    }

    @Override
    public void storeResponse(Handle ignored, String key, int statusCode, String responseBody, long bookingId) {
        records.computeIfPresent(key, (k, existing) ->
                new Record(existing.requestHash(), statusCode, responseBody, bookingId));
    }

    @Override
    public void recordBooking(Handle ignored, String key, long bookingId) {
        records.computeIfPresent(key, (k, existing) ->
                new Record(existing.requestHash(), existing.statusCode(), existing.responseBody(), bookingId));
    }

    @Override
    public Optional<String> keyForBooking(Handle ignored, long bookingId) {
        return records.entrySet().stream()
                .filter(entry -> entry.getValue().bookingId() != null
                        && entry.getValue().bookingId() == bookingId)
                .map(java.util.Map.Entry::getKey)
                .findFirst();
    }

    @Override
    public void release(Handle ignored, String key) {
        records.remove(key);
    }
}
