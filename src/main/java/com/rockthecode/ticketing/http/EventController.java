package com.rockthecode.ticketing.http;

import com.rockthecode.ticketing.http.dto.EventPage;
import com.rockthecode.ticketing.service.EventService;
import io.javalin.http.Context;

/** HTTP in, HTTP out. Parses input, delegates to the service, serializes the result. */
public final class EventController {

    private final EventService events;

    public EventController(EventService events) {
        this.events = events;
    }

    public void list(Context ctx) {
        int limit = Params.queryInt(ctx, "limit", 20, 1, 100);
        int offset = Params.queryInt(ctx, "offset", 0, 0, Integer.MAX_VALUE);
        ctx.json(new EventPage(events.listEvents(limit, offset), limit, offset));
    }

    public void detail(Context ctx) {
        ctx.json(events.getEvent(Params.pathLong(ctx, "id")));
    }

    public void availability(Context ctx) {
        ctx.json(events.getAvailability(Params.pathLong(ctx, "id")));
    }
}
