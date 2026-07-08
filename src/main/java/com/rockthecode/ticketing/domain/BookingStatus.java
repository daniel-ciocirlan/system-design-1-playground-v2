package com.rockthecode.ticketing.domain;

/**
 * Naive checkout lifecycle: PENDING claims the inventory, the gateway is charged
 * synchronously, then CONFIRMED (paid) or FAILED (declined; inventory released).
 * A PENDING booking whose process died mid-checkout keeps its seats forever — S0
 * ships no sweeper on purpose.
 */
public enum BookingStatus {
    PENDING,
    CONFIRMED,
    FAILED
}
