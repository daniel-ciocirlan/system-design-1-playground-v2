package com.rockthecode.ticketing.domain;

/** Money is integer minor units (cents). Never floating point. */
public record PricingTier(long id, long eventId, String name, int priceMinorUnits) {}
