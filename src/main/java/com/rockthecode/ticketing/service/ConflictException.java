package com.rockthecode.ticketing.service;

/** A valid request that lost against current state (seat already sold, event off sale). HTTP 409. */
public class ConflictException extends RuntimeException {

    private final String code;

    public ConflictException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
