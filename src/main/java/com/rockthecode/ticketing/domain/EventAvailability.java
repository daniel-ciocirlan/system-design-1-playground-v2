package com.rockthecode.ticketing.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Read model for GET /events/{id}/availability: the full seat map plus standing
 * capacity. Seat-level detail is not optional — clients (and the k6 harness) need
 * concrete seat ids to call the booking endpoint. Capacity totals count a standing
 * ticket the same as a seat.
 */
public record EventAvailability(
        long eventId,
        int totalCapacity,
        int availableCapacity,
        List<SectionAvailability> sections
) {
    /**
     * For SEATED sections: {@code availableCount} = available seats, {@code rows} filled,
     * {@code standing} null. For STANDING sections: {@code availableCount} = remaining
     * standing tickets, {@code rows} empty, {@code standing} filled.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SectionAvailability(
            long id,
            String name,
            SectionKind kind,
            int availableCount,
            List<RowAvailability> rows,
            StandingAvailability standing
    ) {}

    /** Standing sections price at section level — the price ships with the availability. */
    public record StandingAvailability(int capacity, int sold, int held, int remaining, int priceMinorUnits) {}

    public record RowAvailability(long id, String label, List<SeatView> seats) {}

    public record SeatView(long id, int number, long pricingTierId, SeatStatus status) {}
}
