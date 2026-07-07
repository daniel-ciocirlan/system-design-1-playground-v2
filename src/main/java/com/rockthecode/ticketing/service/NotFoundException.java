package com.rockthecode.ticketing.service;

/** Mapped to HTTP 404 by the ErrorMapper. */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String message) {
        super(message);
    }
}
