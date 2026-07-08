package com.rockthecode.ticketing.service;

/**
 * The gateway never answered. The booking is left PENDING and its seats stay claimed —
 * deliberately (S0 has no reconciliation and no sweeper; a later station earns them).
 * HTTP 502.
 */
public class PaymentUnavailableException extends RuntimeException {

    private final long bookingId;

    public PaymentUnavailableException(long bookingId, Throwable cause) {
        super("payment gateway unavailable; booking " + bookingId + " left PENDING", cause);
        this.bookingId = bookingId;
    }

    public long bookingId() {
        return bookingId;
    }
}
