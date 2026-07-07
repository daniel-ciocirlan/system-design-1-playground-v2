package com.rockthecode.ticketing.domain;

/** A seat joined with its tier price — what the booking path needs in one read. */
public record SeatWithPrice(
        long id,
        long eventId,
        int seatNumber,
        SeatStatus status,
        long pricingTierId,
        int priceMinorUnits
) {}
