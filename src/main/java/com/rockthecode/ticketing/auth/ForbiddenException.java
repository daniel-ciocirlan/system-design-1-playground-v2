package com.rockthecode.ticketing.auth;

/**
 * 401 vs 403, kept distinct on purpose: 401 = "I don't know who you are" (bad or
 * missing token); 403 = "I know exactly who you are, and the answer is no"
 * (e.g. a disabled partner). Conflating them costs integrators hours.
 */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
