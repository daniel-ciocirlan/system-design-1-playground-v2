package com.rockthecode.ticketing.domain;

/**
 * Checkout lifecycle: PENDING claims the inventory, the gateway is charged, then
 * CONFIRMED (paid) or FAILED (declined; inventory released).
 */
public enum BookingStatus {
    PENDING,
    CONFIRMED,
    FAILED
}
