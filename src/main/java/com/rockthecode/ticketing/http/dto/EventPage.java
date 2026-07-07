package com.rockthecode.ticketing.http.dto;

import com.rockthecode.ticketing.domain.Event;

import java.util.List;

/** Response body for GET /events — the page plus the paging inputs it answered. */
public record EventPage(List<Event> items, int limit, int offset) {}
