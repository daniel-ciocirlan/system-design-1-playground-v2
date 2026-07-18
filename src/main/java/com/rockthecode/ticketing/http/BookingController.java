package com.rockthecode.ticketing.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.auth.BearerAuth;
import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.domain.StandingOrder;
import com.rockthecode.ticketing.http.dto.BookingRequest;
import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.ValidationException;
import com.rockthecode.ticketing.tenancy.TenantThrottle;
import com.rockthecode.ticketing.service.ValidationException.FieldError;
import io.javalin.http.Context;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** HTTP in, HTTP out. Input validation happens here; business rules live in the service. */
public final class BookingController {

    private static final int MAX_TICKETS_PER_BOOKING = 10;
    private final BookingService bookings;
    private final BearerAuth auth;
    private final ReadRouter readRouter;
    private final TenantThrottle throttle;
    private final ObjectMapper objectMapper;

    public BookingController(BookingService bookings, BearerAuth auth, ReadRouter readRouter,
                             TenantThrottle throttle, ObjectMapper objectMapper) {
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
        String idempotencyKey = idempotencyKey(ctx);
        BookingRequest request = parseBody(ctx);
        validate(request);
        List<Long> seatIds = request.seatIds() == null ? List.of() : request.seatIds();
        List<StandingOrder> standing = request.standing() == null ? List.of()
                : request.standing().stream()
                        .map(item -> new StandingOrder(item.sectionId(), item.quantity()))
                        .toList();
        switch (bookings.book(customerId, eventId, seatIds, standing, idempotencyKey)) {
            // fresh and replayed responses go out as the SAME stored bytes — the
            // whole idempotency contract is "the retry cannot tell the difference"
            case BookingService.BookingResult.Fresh fresh ->
                    ctx.status(201).contentType("application/json").result(fresh.responseBody());
            case BookingService.BookingResult.Replayed replayed -> ctx.status(replayed.statusCode())
                    .contentType("application/json")
                    .header("Idempotency-Replayed", "true")
                    .result(replayed.responseBody());
        }
        // the RYW handshake, write side: minted AFTER the settle committed, so a
        // read carrying this token can never be served a past without this booking
        mintConsistencyToken(ctx, readRouter);
    }

    public void myBookings(Context ctx) {
        long customerId = auth.requireCustomer(ctx);
        ctx.json(bookings.bookingsForCustomer(customerId, ctx.header(ReadRouter.TOKEN_HEADER)));
    }

    /** Stamps the response with the primary's post-commit WAL position (no replica = no header). */
    static void mintConsistencyToken(Context ctx, ReadRouter readRouter) {
        String token = readRouter.mintToken();
        if (token != null) {
            ctx.header(ReadRouter.TOKEN_HEADER, token);
        }
    }

    private static String idempotencyKey(Context ctx) {
        String key = ctx.header("Idempotency-Key");
        if (key == null) {
            return null;
        }
        key = key.trim();
        if (key.length() < 8 || key.length() > 128) {
            throw new ValidationException("Idempotency-Key",
                    "must be 8..128 characters (a UUID is a fine choice)");
        }
        return key;
    }

    // why: we parse the body ourselves instead of using ctx.bodyAsClass so that a
    // malformed payload becomes our structured 400, not a framework-flavored error.
    private BookingRequest parseBody(Context ctx) {
        try {
            return objectMapper.readValue(ctx.body(), BookingRequest.class);
        } catch (JsonProcessingException e) {
            throw new ValidationException("body", "malformed JSON request body");
        }
    }

    static void validate(BookingRequest request) {
        List<FieldError> errors = new ArrayList<>();

        List<Long> seatIds = request.seatIds() == null ? List.of() : request.seatIds();
        List<BookingRequest.StandingItem> standing = request.standing() == null ? List.of() : request.standing();

        if (seatIds.isEmpty() && standing.isEmpty()) {
            errors.add(new FieldError("request", "must request at least one seat or standing ticket"));
        }

        int standingQuantity = 0;
        if (!seatIds.isEmpty()) {
            if (seatIds.contains(null)) {
                errors.add(new FieldError("seatIds", "must not contain nulls"));
            } else if (new HashSet<>(seatIds).size() != seatIds.size()) {
                errors.add(new FieldError("seatIds", "must not contain duplicates"));
            }
        }
        if (!standing.isEmpty()) {
            Set<Long> sectionIds = new HashSet<>();
            for (BookingRequest.StandingItem item : standing) {
                if (item == null || item.sectionId() == null) {
                    errors.add(new FieldError("standing", "every item needs a sectionId"));
                    break;
                }
                if (!sectionIds.add(item.sectionId())) {
                    errors.add(new FieldError("standing", "duplicate sectionId " + item.sectionId()));
                }
                if (item.quantity() == null || item.quantity() < 1) {
                    errors.add(new FieldError("standing",
                            "quantity for section " + item.sectionId() + " must be at least 1"));
                } else {
                    standingQuantity += item.quantity();
                }
            }
        }

        if (seatIds.size() + standingQuantity > MAX_TICKETS_PER_BOOKING) {
            errors.add(new FieldError("request",
                    "at most " + MAX_TICKETS_PER_BOOKING + " tickets (seats + standing) per booking"));
        }

        if (!errors.isEmpty()) {
            throw new ValidationException(errors);
        }
    }
}
