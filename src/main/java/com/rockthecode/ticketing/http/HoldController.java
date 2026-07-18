package com.rockthecode.ticketing.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.auth.BearerAuth;
import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.domain.StandingOrder;
import com.rockthecode.ticketing.http.dto.BookingRequest;
import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.HoldService;
import com.rockthecode.ticketing.service.ValidationException;
import com.rockthecode.ticketing.tenancy.TenantThrottle;
import io.javalin.http.Context;

import java.util.List;

/**
 * The hold lifecycle over HTTP. A hold request has the same body shape as a booking
 * request — it IS a booking request, minus the money. Confirm takes no body: the
 * hold already says what's wanted, and the hold id is the intent's identity.
 */
public final class HoldController {

    private final HoldService holdService;
    private final BookingService bookings;
    private final BearerAuth auth;
    private final ReadRouter readRouter;
    private final TenantThrottle throttle;
    private final ObjectMapper objectMapper;

    public HoldController(HoldService holdService, BookingService bookings,
                          BearerAuth auth, ReadRouter readRouter, TenantThrottle throttle,
                          ObjectMapper objectMapper) {
        this.holdService = holdService;
        this.bookings = bookings;
        this.auth = auth;
        this.readRouter = readRouter;
        this.throttle = throttle;
        this.objectMapper = objectMapper;
    }

    public void create(Context ctx) {
        long customerId = auth.requireCustomer(ctx);
        long eventId = Params.pathLong(ctx, "id");
        throttle.admit(ctx, eventId);
        BookingRequest request = parseBody(ctx);
        BookingController.validate(request);
        List<Long> seatIds = request.seatIds() == null ? List.of() : request.seatIds();
        List<StandingOrder> standing = request.standing() == null ? List.of()
                : request.standing().stream()
                        .map(item -> new StandingOrder(item.sectionId(), item.quantity()))
                        .toList();
        ctx.status(201).json(holdService.create(customerId, eventId, seatIds, standing));
        // every write that changes availability mints a token — a hold takes
        // seats off the map just as surely as a sale does
        BookingController.mintConsistencyToken(ctx, readRouter);
    }

    public void confirm(Context ctx) {
        long customerId = auth.requireCustomer(ctx);
        long holdId = Params.pathLong(ctx, "id");
        ctx.status(201).json(bookings.confirmHold(customerId, holdId));
        BookingController.mintConsistencyToken(ctx, readRouter);
    }

    public void release(Context ctx) {
        long customerId = auth.requireCustomer(ctx);
        long holdId = Params.pathLong(ctx, "id");
        holdService.release(customerId, holdId);
        ctx.status(204);
        BookingController.mintConsistencyToken(ctx, readRouter);
    }

    private BookingRequest parseBody(Context ctx) {
        try {
            return objectMapper.readValue(ctx.body(), BookingRequest.class);
        } catch (JsonProcessingException e) {
            throw new ValidationException("body", "malformed JSON request body");
        }
    }
}
