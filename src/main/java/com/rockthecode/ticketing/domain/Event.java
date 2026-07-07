package com.rockthecode.ticketing.domain;

import java.time.Instant;

public record Event(
        long id,
        long organizerId,
        String name,
        String venueName,
        Instant startsAt,
        EventStatus status
) {}
