package com.rockthecode.ticketing.service;

import com.rockthecode.ticketing.domain.BookingConfirmation;
import com.rockthecode.ticketing.domain.Event;
import com.rockthecode.ticketing.domain.EventStatus;
import com.rockthecode.ticketing.domain.SeatStatus;
import com.rockthecode.ticketing.domain.SeatWithPrice;
import com.rockthecode.ticketing.domain.SectionKind;
import com.rockthecode.ticketing.domain.StandingOrder;
import com.rockthecode.ticketing.repository.BookingRepository;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The write path. THE transaction boundary of this codebase lives here, in the
 * service layer: {@link #book} opens one transaction, calls several repository
 * methods against the same handle, and commits or rolls back as a unit.
 * Repositories never manage transactions themselves.
 */
public final class BookingService {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);

    private final Jdbi jdbi;
    private final EventRepository events;
    private final SeatRepository seats;
    private final SectionRepository sections;
    private final BookingRepository bookings;

    public BookingService(Jdbi jdbi, EventRepository events, SeatRepository seats,
                          SectionRepository sections, BookingRepository bookings) {
        this.jdbi = jdbi;
        this.events = events;
        this.seats = seats;
        this.sections = sections;
        this.bookings = bookings;
    }

    /**
     * One booking = any mix of individual seats and standing tickets, sold in one
     * transaction. Either list may be empty (the controller guarantees not both).
     */
    public BookingConfirmation book(long eventId, String customerName,
                                    List<Long> seatIds, List<StandingOrder> standing) {
        BookingConfirmation confirmation = jdbi.inTransaction(handle -> {
            Event event = events.findById(handle, eventId)
                    .orElseThrow(() -> new NotFoundException("event " + eventId + " not found"));
            if (event.status() != EventStatus.ON_SALE) {
                throw new ConflictException("EVENT_NOT_ON_SALE",
                        "event " + eventId + " is not on sale (status: " + event.status() + ")");
            }

            // --- check phase: seats must be AVAILABLE, standing sections must have room ---
            List<SeatWithPrice> requestedSeats = List.of();
            if (!seatIds.isEmpty()) {
                requestedSeats = seats.findByIdsWithPrice(handle, seatIds);
                rejectUnknownOrForeignSeats(eventId, seatIds, requestedSeats);
                List<Long> alreadySold = requestedSeats.stream()
                        .filter(seat -> seat.status() == SeatStatus.SOLD)
                        .map(SeatWithPrice::id)
                        .toList();
                if (!alreadySold.isEmpty()) {
                    throw new ConflictException("SEAT_ALREADY_SOLD",
                            "seats already sold: " + alreadySold);
                }
            }

            Map<Long, SectionRepository.SectionInfo> standingSections = Map.of();
            if (!standing.isEmpty()) {
                standingSections = validateStandingSections(handle, eventId, standing);
                for (StandingOrder order : standing) {
                    int capacity = standingSections.get(order.sectionId()).standingCapacity();
                    int sold = sections.countStandingSold(handle, order.sectionId());
                    int remaining = capacity - sold;
                    if (order.quantity() > remaining) {
                        throw new ConflictException("STANDING_SOLD_OUT",
                                "not enough standing capacity in section " + order.sectionId()
                                        + ": requested " + order.quantity() + ", remaining " + Math.max(0, remaining));
                    }
                }
            }

            // why: DELIBERATE check-then-write race, on both ticket kinds. Between the
            // checks above and the writes below, a concurrent transaction (READ COMMITTED)
            // can pass the same checks — a seat gets sold twice, a standing section gets
            // oversold past capacity. This is S0's intentional naivety; a later station
            // makes it fail visibly and fixes it.
            if (!seatIds.isEmpty()) {
                seats.markSold(handle, seatIds);
            }

            long total = requestedSeats.stream().mapToLong(SeatWithPrice::priceMinorUnits).sum();
            for (StandingOrder order : standing) {
                total += (long) standingSections.get(order.sectionId()).priceMinorUnits() * order.quantity();
            }

            BookingRepository.Inserted inserted = bookings.insert(handle, eventId, customerName, total);
            if (!requestedSeats.isEmpty()) {
                bookings.insertSeats(handle, inserted.id(), requestedSeats);
            }
            for (StandingOrder order : standing) {
                bookings.insertStandingTickets(handle, inserted.id(), order.sectionId(),
                        order.quantity(), standingSections.get(order.sectionId()).priceMinorUnits());
            }

            return new BookingConfirmation(
                    inserted.id(), eventId,
                    requestedSeats.stream().map(SeatWithPrice::id).toList(),
                    standing, total, inserted.createdAt());
        });

        // why: logged after the lambda returns, i.e. after COMMIT — a booking is only news
        // once it is durable.
        log.info("booking created: bookingId={}, eventId={}, seats={}, standing={}, totalMinorUnits={}",
                confirmation.bookingId(), eventId, confirmation.seatIds(), confirmation.standing(),
                confirmation.totalMinorUnits());
        return confirmation;
    }

    /** Standing orders must reference existing, STANDING-kind sections of this event. */
    private Map<Long, SectionRepository.SectionInfo> validateStandingSections(
            Handle handle, long eventId, List<StandingOrder> standing) {
        List<Long> sectionIds = standing.stream().map(StandingOrder::sectionId).toList();
        Map<Long, SectionRepository.SectionInfo> found = sections.findByIds(handle, sectionIds).stream()
                .collect(Collectors.toMap(SectionRepository.SectionInfo::id, Function.identity()));

        List<Long> unknown = sectionIds.stream().filter(id -> !found.containsKey(id)).toList();
        if (!unknown.isEmpty()) {
            throw new ValidationException("standing", "unknown section ids: " + unknown);
        }
        List<Long> foreign = found.values().stream()
                .filter(section -> section.eventId() != eventId)
                .map(SectionRepository.SectionInfo::id)
                .toList();
        if (!foreign.isEmpty()) {
            throw new ValidationException("standing",
                    "sections do not belong to event " + eventId + ": " + foreign);
        }
        List<Long> seated = found.values().stream()
                .filter(section -> section.kind() != SectionKind.STANDING)
                .map(SectionRepository.SectionInfo::id)
                .toList();
        if (!seated.isEmpty()) {
            throw new ValidationException("standing",
                    "sections are seated, not standing: " + seated + " (book seats there instead)");
        }
        return found;
    }

    private static void rejectUnknownOrForeignSeats(long eventId, List<Long> requestedIds, List<SeatWithPrice> found) {
        if (found.size() != requestedIds.size()) {
            Set<Long> foundIds = new HashSet<>();
            for (SeatWithPrice seat : found) {
                foundIds.add(seat.id());
            }
            List<Long> unknown = requestedIds.stream().filter(id -> !foundIds.contains(id)).toList();
            throw new ValidationException("seatIds", "unknown seat ids: " + unknown);
        }
        List<Long> foreign = found.stream()
                .filter(seat -> seat.eventId() != eventId)
                .map(SeatWithPrice::id)
                .toList();
        if (!foreign.isEmpty()) {
            throw new ValidationException("seatIds",
                    "seats do not belong to event " + eventId + ": " + foreign);
        }
    }
}
