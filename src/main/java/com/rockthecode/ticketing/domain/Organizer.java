package com.rockthecode.ticketing.domain;

import java.time.Instant;

public record Organizer(long id, String name, Instant createdAt) {}
