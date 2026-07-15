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
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The write path. THE transaction boundaries of this codebase live here, in the
 * service layer. Checkout is three steps:
 *
 *   txn 1  claim inventory + insert booking PENDING
 *   ---    charge the gateway (no transaction open during the external call)
 *   txn 2  settle: CONFIRMED, or FAILED + inventory released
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
    private final TransactionIsolationLevel claimIsolation;

    public BookingService(Jdbi jdbi, EventRepository events, SeatRepository seats,
                          SectionRepository sections, BookingRepository bookings,
                          PaymentRepository payments, PaymentGateway gateway,
                          TransactionIsolationLevel claimIsolation) {
        this.jdbi = jdbi;
        this.events = events;
        this.seats = seats;
        this.sections = sections;
        this.bookings = bookings;
        this.payments = payments;
        this.gateway = gateway;
        this.claimIsolation = claimIsolation;
    }

    /** What txn 1 claimed — everything the settle step needs. */
    private record Claim(long bookingId, long total, java.time.Instant createdAt,
                         List<SeatWithPrice> seats, List<StandingOrder> standing) {}

    public BookingConfirmation book(long customerId, long eventId,
                                    List<Long> seatIds, List<StandingOrder> standing) {
        // ----- txn 1: claim inventory, booking born PENDING ---------------------
        Claim claim;
        try {
            claim = jdbi.inTransaction(claimIsolation, handle ->
                    claimInventory(handle, customerId, eventId, seatIds, standing));
        } catch (RuntimeException e) {
            throw translateClaimFailure(e);
        }

        // why: txn 1 is committed before the charge so no pooled DB connection is
        // held while waiting on an external service.
        PaymentGateway.ChargeResult charge;
        try {
            charge = gateway.charge(claim.total(), "booking-" + claim.bookingId());
        } catch (PaymentGatewayException e) {
            log.warn("gateway unreachable; booking {} left PENDING", claim.bookingId(), e);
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

    /**
     * The database can reject a claim for reasons that are not bugs but concurrency
     * outcomes; each becomes a clean 409 the client can retry:
     *   40001  serialization_failure (REPEATABLE_READ/SERIALIZABLE detected a conflict)
     *   40P01  deadlock_detected (two multi-ticket claims locked in opposite order)
     *   23505  unique_violation (another transaction sold one of these seats first)
     */
    private RuntimeException translateClaimFailure(RuntimeException e) {
        String sqlState = sqlStateOf(e);
        if ("40001".equals(sqlState) || "40P01".equals(sqlState)) {
            return new ConflictException("BOOKING_CONFLICT",
                    "another booking raced yours; nothing was charged — retry");
        }
        if ("23505".equals(sqlState)) {
            return new ConflictException("SEAT_ALREADY_SOLD",
                    "another booking took one of these seats first; nothing was charged");
        }
        return e;
    }

    private static String sqlStateOf(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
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
        // for update: holds a row lock per section until this claim commits, so the
        // count-vs-capacity check below cannot race a concurrent claim (write skew)
        Map<Long, SectionRepository.SectionInfo> found = sections.findByIdsForUpdate(handle, sectionIds).stream()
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
