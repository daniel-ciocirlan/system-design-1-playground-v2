package com.rockthecode.ticketing.domain;

import java.time.Instant;

public record Booking(
        long id,
        long eventId,
        long customerId,
        BookingStatus status,
        long totalMinorUnits,
        Instant createdAt
) {}
