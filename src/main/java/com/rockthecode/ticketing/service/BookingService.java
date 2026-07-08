package com.rockthecode.ticketing.service;

import com.rockthecode.ticketing.domain.BookingConfirmation;
import com.rockthecode.ticketing.domain.BookingStatus;
import com.rockthecode.ticketing.domain.CustomerBooking;
import com.rockthecode.ticketing.domain.Event;
import com.rockthecode.ticketing.domain.EventStatus;
import com.rockthecode.ticketing.domain.SeatStatus;
import com.rockthecode.ticketing.domain.SeatWithPrice;
import com.rockthecode.ticketing.domain.SectionKind;
import com.rockthecode.ticketing.domain.StandingOrder;
import com.rockthecode.ticketing.payment.PaymentGateway;
import com.rockthecode.ticketing.payment.PaymentGatewayException;
import com.rockthecode.ticketing.repository.BookingRepository;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.PaymentRepository;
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
 * The write path. THE transaction boundaries of this codebase live here, in the
 * service layer. The naive checkout is three visible steps:
 *
 *   txn 1  claim inventory (check-then-write) + insert booking PENDING
 *   ---    charge the gateway SYNCHRONOUSLY — no transaction open, but the request
 *          thread waits, so our p99 contains the gateway's latency (S5 fuel)
 *   txn 2  settle: CONFIRMED, or FAILED + inventory released
 *
 * Failure modes shipped on purpose:
 *   - gateway timeout/crash between txn 1 and txn 2 -> booking stays PENDING and its
 *     seats stay claimed forever (no sweeper in S0; S5 formalizes these proto-holds)
 *   - a client that times out and retries creates a SECOND booking and a SECOND
 *     charge for the same intent (no idempotency keys in S0; S4 earns them)
 */
public final class BookingService {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);

    private final Jdbi jdbi;
    private final EventRepository events;
    private final SeatRepository seats;
    private final SectionRepository sections;
    private final BookingRepository bookings;
    private final PaymentRepository payments;
    private final PaymentGateway gateway;

    public BookingService(Jdbi jdbi, EventRepository events, SeatRepository seats,
                          SectionRepository sections, BookingRepository bookings,
                          PaymentRepository payments, PaymentGateway gateway) {
        this.jdbi = jdbi;
        this.events = events;
        this.seats = seats;
        this.sections = sections;
        this.bookings = bookings;
        this.payments = payments;
        this.gateway = gateway;
    }

    /** What txn 1 claimed — everything the settle step needs. */
    private record Claim(long bookingId, long total, java.time.Instant createdAt,
                         List<SeatWithPrice> seats, List<StandingOrder> standing) {}

    public BookingConfirmation book(long customerId, long eventId,
                                    List<Long> seatIds, List<StandingOrder> standing) {
        // ----- txn 1: claim inventory, booking born PENDING ---------------------
        Claim claim = jdbi.inTransaction(handle ->
                claimInventory(handle, customerId, eventId, seatIds, standing));

        // ----- synchronous charge — the request thread waits on someone else's
        // computer. Deliberate: closing txn 1 first means no pooled connection is
        // held during the wait, but the latency coupling remains (S5's break).
        PaymentGateway.ChargeResult charge;
        try {
            charge = gateway.charge(claim.total(), "booking-" + claim.bookingId());
        } catch (PaymentGatewayException e) {
            // why: naive — nothing is rolled back. The PENDING booking keeps its
            // seats claimed with no expiry. Worse: on a TIMEOUT the gateway may have
            // completed the charge after we hung up — money taken, no confirmed
            // booking, and no payments row on our side; only the gateway knows.
            // S0 has no sweeper and no reconciliation, on purpose (S4/S5 fuel).
            log.warn("gateway unreachable; booking {} left PENDING with inventory claimed",
                    claim.bookingId(), e);
            throw new PaymentUnavailableException(claim.bookingId(), e);
        }

        // ----- txn 2: settle ------------------------------------------------------
        if (charge.succeeded()) {
            jdbi.useTransaction(handle -> {
                payments.insert(handle, claim.bookingId(), claim.total(), "SUCCEEDED", charge.paymentId());
                bookings.updateStatus(handle, claim.bookingId(), BookingStatus.CONFIRMED);
            });
            BookingConfirmation confirmation = new BookingConfirmation(
                    claim.bookingId(), eventId, BookingStatus.CONFIRMED,
                    claim.seats().stream().map(SeatWithPrice::id).toList(),
                    claim.standing(), claim.total(), claim.createdAt());
            // why: logged after COMMIT — a booking is only news once it is durable.
            log.info("booking confirmed: bookingId={}, customerId={}, eventId={}, seats={}, standing={}, totalMinorUnits={}",
                    claim.bookingId(), customerId, eventId, confirmation.seatIds(), standing, claim.total());
            return confirmation;
        }

        jdbi.useTransaction(handle -> {
            payments.insert(handle, claim.bookingId(), claim.total(), "DECLINED", charge.paymentId());
            bookings.updateStatus(handle, claim.bookingId(), BookingStatus.FAILED);
            if (!seatIds.isEmpty()) {
                seats.markAvailable(handle, seatIds);
            }
            bookings.deleteTicketLines(handle, claim.bookingId());
        });
        log.info("booking failed (payment declined): bookingId={}, customerId={}, eventId={}",
                claim.bookingId(), customerId, eventId);
        throw new PaymentDeclinedException(claim.bookingId());
    }

    public List<CustomerBooking> bookingsForCustomer(long customerId) {
        return jdbi.withHandle(handle -> bookings.listForCustomer(handle, customerId));
    }

    private Claim claimInventory(Handle handle, long customerId, long eventId,
                                 List<Long> seatIds, List<StandingOrder> standing) {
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
                throw new ConflictException("SEAT_ALREADY_SOLD", "seats already sold: " + alreadySold);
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

        BookingRepository.Inserted inserted = bookings.insert(handle, eventId, customerId, total);
        if (!requestedSeats.isEmpty()) {
            bookings.insertSeats(handle, inserted.id(), requestedSeats);
        }
        for (StandingOrder order : standing) {
            bookings.insertStandingTickets(handle, inserted.id(), order.sectionId(),
                    order.quantity(), standingSections.get(order.sectionId()).priceMinorUnits());
        }
        return new Claim(inserted.id(), total, inserted.createdAt(), requestedSeats, standing);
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
