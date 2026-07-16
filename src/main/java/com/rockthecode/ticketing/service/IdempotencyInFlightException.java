package com.rockthecode.ticketing.service;

/**
 * The original request with this key is still executing and its outcome is unknown.
 * Honest uncertainty: we will not run the intent twice, and we will not guess.
 */
public class IdempotencyInFlightException extends RuntimeException {

    public IdempotencyInFlightException(String key) {
        super("the request with Idempotency-Key '" + key
                + "' is still in flight; retry shortly to receive its result");
    }
}
