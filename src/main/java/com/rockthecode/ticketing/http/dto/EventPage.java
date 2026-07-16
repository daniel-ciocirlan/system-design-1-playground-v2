package com.rockthecode.ticketing.http.dto;

import com.rockthecode.ticketing.domain.Event;

import java.util.List;

/**
 * Response body for GET /v1/events. nextCursor is the opaque token for the next
 * page; it is always present in the JSON and null exactly when this is the last
 * page — consumers branch on null, they never count items.
 */
public record EventPage(List<Event> items, String nextCursor) {}
