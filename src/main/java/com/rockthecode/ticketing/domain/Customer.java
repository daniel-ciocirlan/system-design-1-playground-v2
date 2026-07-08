package com.rockthecode.ticketing.domain;

import java.time.Instant;

/** passwordHash never leaves the process — controllers serialize explicit view records. */
public record Customer(long id, String email, String fullName, String passwordHash, Instant createdAt) {}
