package com.rockthecode.ticketing.domain;

/** One sellable seat at one event: per-show state referencing the venue's physical seat. */
public record Seat(
        long id,
        long eventId,
        long venueSeatId,
        long pricingTierId,
        SeatStatus status
) {}
