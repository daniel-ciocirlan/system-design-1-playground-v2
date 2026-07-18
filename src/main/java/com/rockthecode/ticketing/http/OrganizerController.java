package com.rockthecode.ticketing.http;

import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.http.dto.EventList;
import com.rockthecode.ticketing.service.EventService;
import io.javalin.http.Context;

/** HTTP in, HTTP out. */
public final class OrganizerController {

    private final EventService events;

    public OrganizerController(EventService events) {
        this.events = events;
    }

    public void listEvents(Context ctx) {
        ctx.json(new EventList(events.eventsForOrganizer(Params.pathLong(ctx, "id"),
                ctx.header(ReadRouter.TOKEN_HEADER))));
    }
}
