package com.rockthecode.ticketing.domain;

import java.time.Instant;

public record Booking(
        long id,
        long eventId,
        String customerName,
        long totalMinorUnits,
        Instant createdAt
) {}
