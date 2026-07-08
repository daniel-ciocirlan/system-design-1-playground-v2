package com.rockthecode.ticketing.auth;

/** Missing/invalid credentials or token. Mapped to HTTP 401 by the ErrorMapper. */
public class UnauthorizedException extends RuntimeException {

    public UnauthorizedException(String message) {
        super(message);
    }
}
