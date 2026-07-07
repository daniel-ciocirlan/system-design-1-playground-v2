package com.rockthecode.ticketing.http.dto;

import com.rockthecode.ticketing.domain.Event;

import java.util.List;

/** Response body for GET /organizers/{id}/events (unpaginated by design — small per organizer). */
public record EventList(List<Event> items) {}
