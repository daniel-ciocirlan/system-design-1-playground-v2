package com.rockthecode.ticketing.http;

import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.domain.Event;
import com.rockthecode.ticketing.http.dto.EventPage;
import com.rockthecode.ticketing.service.EventService;
import com.rockthecode.ticketing.service.ValidationException;
import com.rockthecode.ticketing.tenancy.TenantThrottle;
import io.javalin.http.Context;

/**
 * HTTP in, HTTP out. Parses input, delegates to the service, serializes the result.
 * Reads forward the caller's X-Consistency-Token (if any) so the read router can
 * honor read-your-writes; clients that never write simply never send one.
 */
public final class EventController {

    private final EventService events;
    private final TenantThrottle throttle;

    public EventController(EventService events, TenantThrottle throttle) {
        this.events = events;
        this.throttle = throttle;
    }

    public void list(Context ctx) {
        int limit = Params.queryInt(ctx, "limit", 20, 1, 100);
        // offset is gone from the v1 contract; a client sending it gets told what
        // to use instead, not a silently-ignored parameter.
        if (ctx.queryParam("offset") != null) {
            throw new ValidationException("offset",
                    "offset pagination is not supported; pass the previous page's nextCursor as ?cursor= (see docs/api.md)");
        }
        String rawCursor = ctx.queryParam("cursor");
        EventCursor cursor = (rawCursor == null || rawCursor.isBlank())
                ? null
                : EventCursor.decode(rawCursor);

        EventService.EventSlice slice = events.listEvents(limit,
                cursor == null ? null : cursor.startsAt(),
                cursor == null ? null : cursor.id(),
                ctx.header(ReadRouter.TOKEN_HEADER));

        String nextCursor = null;
        if (slice.hasMore()) {
            Event last = slice.items().getLast();
            nextCursor = EventCursor.encode(last.startsAt(), last.id());
        }
        ctx.json(new EventPage(slice.items(), nextCursor));
    }

    // detail + availability serve pre-serialized JSON: these are the cached hot
    // reads (S10), and what the cache stores is the response representation
    public void detail(Context ctx) {
        long eventId = Params.pathLong(ctx, "id");
        throttle.admit(ctx, eventId);
        ctx.contentType("application/json")
                .result(events.getEventJson(eventId, ctx.header(ReadRouter.TOKEN_HEADER)));
    }

    public void availability(Context ctx) {
        long eventId = Params.pathLong(ctx, "id");
        throttle.admit(ctx, eventId);
        ctx.contentType("application/json")
                .result(events.getAvailabilityJson(eventId, ctx.header(ReadRouter.TOKEN_HEADER)));
    }
}
