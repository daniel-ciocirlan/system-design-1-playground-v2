package com.rockthecode.ticketing.http.dto;

import java.util.List;

/**
 * Request body for POST /events/{id}/bookings. A booking is any mix of individual
 * seats ({@code seatIds}) and standing tickets ({@code standing}); at least one of
 * the two must be non-empty.
 */
public record BookingRequest(String customerName, List<Long> seatIds, List<StandingItem> standing) {

    /** Boxed types on purpose: null-checking is the controller's job, not Jackson's. */
    public record StandingItem(Long sectionId, Integer quantity) {}
}
