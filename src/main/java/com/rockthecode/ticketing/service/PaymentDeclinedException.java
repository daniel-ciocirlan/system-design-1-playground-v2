package com.rockthecode.ticketing.service;

/** The gateway answered and said no. Booking FAILED, inventory released. HTTP 402. */
public class PaymentDeclinedException extends RuntimeException {

    private final long bookingId;

    public PaymentDeclinedException(long bookingId) {
        super("payment declined for booking " + bookingId);
        this.bookingId = bookingId;
    }

    public long bookingId() {
        return bookingId;
    }
}
