package com.rockthecode.ticketing.service;

/** Same Idempotency-Key, different request — a client bug worth a loud, precise error. */
public class IdempotencyKeyReuseException extends RuntimeException {

    public IdempotencyKeyReuseException(String key) {
        super("Idempotency-Key '" + key + "' was already used for a DIFFERENT request; "
                + "keys must be unique per intent — generate a fresh one");
    }
}
