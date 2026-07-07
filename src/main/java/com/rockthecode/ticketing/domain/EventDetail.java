package com.rockthecode.ticketing.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/** Read model for GET /events/{id}: the event plus a sections/tiers summary. */
public record EventDetail(
        long id,
        long organizerId,
        String name,
        String venueName,
        Instant startsAt,
        EventStatus status,
        List<SectionSummary> sections,
        List<PricingTier> pricingTiers
) {
    /** {@code standingCapacity} is set for STANDING sections, null for SEATED ones. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SectionSummary(
            long id,
            String name,
            SectionKind kind,
            int rowCount,
            int seatCount,
            Integer standingCapacity
    ) {}
}
