package com.rockthecode.ticketing.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.domain.BookingConfirmation;
import com.rockthecode.ticketing.domain.StandingOrder;
import com.rockthecode.ticketing.http.dto.BookingRequest;
import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.ValidationException;
import com.rockthecode.ticketing.service.ValidationException.FieldError;
import io.javalin.http.Context;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** HTTP in, HTTP out. Input validation happens here; business rules live in the service. */
public final class BookingController {

    private static final int MAX_TICKETS_PER_BOOKING = 10;
    private static final int MAX_CUSTOMER_NAME_LENGTH = 200;

    private final BookingService bookings;
    private final ObjectMapper objectMapper;

    public BookingController(BookingService bookings, ObjectMapper objectMapper) {
        this.bookings = bookings;
        this.objectMapper = objectMapper;
    }

    public void create(Context ctx) {
        long eventId = Params.pathLong(ctx, "id");
        BookingRequest request = parseBody(ctx);
        validate(request);
        List<Long> seatIds = request.seatIds() == null ? List.of() : request.seatIds();
        List<StandingOrder> standing = request.standing() == null ? List.of()
                : request.standing().stream()
                        .map(item -> new StandingOrder(item.sectionId(), item.quantity()))
                        .toList();
        BookingConfirmation confirmation =
                bookings.book(eventId, request.customerName().trim(), seatIds, standing);
        ctx.status(201).json(confirmation);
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

    private static void validate(BookingRequest request) {
        List<FieldError> errors = new ArrayList<>();

        String name = request.customerName();
        if (name == null || name.isBlank()) {
            errors.add(new FieldError("customerName", "must not be blank"));
        } else if (name.length() > MAX_CUSTOMER_NAME_LENGTH) {
            errors.add(new FieldError("customerName", "must be at most " + MAX_CUSTOMER_NAME_LENGTH + " characters"));
        }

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
