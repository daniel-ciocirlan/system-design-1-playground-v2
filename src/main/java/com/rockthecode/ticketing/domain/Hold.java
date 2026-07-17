package com.rockthecode.ticketing.domain;

import java.time.Instant;

/**
 * A customer's exclusive claim on inventory, with a deadline. A hold with a
 * bookingId attached is mid-payment: its outcome is the reconciler's to decide,
 * never the sweeper's.
 */
public record Hold(
        long id,
        long eventId,
        long customerId,
        String status,
        Instant expiresAt,
        Long bookingId,
        Instant createdAt
) {
    public boolean active() {
        return "ACTIVE".equals(status);
    }

    public boolean expired(Instant now) {
        return now.isAfter(expiresAt);
    }
}
