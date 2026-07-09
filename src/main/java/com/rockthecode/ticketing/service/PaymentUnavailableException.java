package com.rockthecode.ticketing.service;

/** The gateway never answered; the booking remains PENDING. HTTP 502. */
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
