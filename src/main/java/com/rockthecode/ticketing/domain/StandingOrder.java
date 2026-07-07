package com.rockthecode.ticketing.domain;

/** A request for {@code quantity} standing tickets in one standing section. */
public record StandingOrder(long sectionId, int quantity) {}
