package com.rockthecode.ticketing.domain;

import java.time.Instant;

/** Read model for GET /me/bookings — one row per booking with display context. */
public record CustomerBooking(
        long bookingId,
        long eventId,
        String eventName,
        String venueName,
        Instant startsAt,
        BookingStatus status,
        long totalMinorUnits,
        Instant createdAt,
        int seatCount,
        int standingCount
) {}
