package com.rockthecode.ticketing.domain;

import java.time.Instant;
import java.util.List;

/** Read model returned by POST /events/{id}/bookings. */
public record BookingConfirmation(
        long bookingId,
        long eventId,
        BookingStatus status,
        List<Long> seatIds,
        List<StandingOrder> standing,
        long totalMinorUnits,
        Instant createdAt
) {}
