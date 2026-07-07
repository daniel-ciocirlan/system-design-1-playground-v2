package com.rockthecode.ticketing.ops;

/** Thrown at requests that arrive while the server is draining. Mapped to HTTP 503. */
public class ShutdownInProgressException extends RuntimeException {

    public ShutdownInProgressException() {
        super("shutdown in progress");
    }
}
