package com.rockthecode.ticketing.domain;

public record Seat(
        long id,
        long rowId,
        long eventId,
        long pricingTierId,
        int seatNumber,
        SeatStatus status
) {}
