package com.rockthecode.ticketing.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.auth.Tokens;
import com.rockthecode.ticketing.domain.BookingConfirmation;
import com.rockthecode.ticketing.domain.BookingStatus;
import com.rockthecode.ticketing.idempotency.IdempotencyStore;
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
    private final IdempotencyStore idempotency;
    private final ObjectMapper objectMapper;
    // how long a duplicate request waits for the original's outcome before giving
    // up with 409 IN_FLIGHT — must exceed the gateway's worst case (timeout + margin)
    private final long replayWaitMs;

    public BookingService(Jdbi jdbi, EventRepository events, SeatRepository seats,
                          SectionRepository sections, BookingRepository bookings,
                          PaymentRepository payments, PaymentGateway gateway,
                          TransactionIsolationLevel claimIsolation,
                          IdempotencyStore idempotency, ObjectMapper objectMapper,
                          long replayWaitMs) {
        this.jdbi = jdbi;
        this.events = events;
        this.seats = seats;
        this.sections = sections;
        this.bookings = bookings;
        this.payments = payments;
        this.gateway = gateway;
        this.claimIsolation = claimIsolation;
        this.idempotency = idempotency;
        this.objectMapper = objectMapper;
        this.replayWaitMs = replayWaitMs;
    }

    /** What txn 1 claimed — everything the settle step needs. */
    private record Claim(long bookingId, long total, java.time.Instant createdAt,
                         List<SeatWithPrice> seats, List<StandingOrder> standing) {}

    /** A booking call either executed the intent or replayed a previous execution. */
    public sealed interface BookingResult {
        /** Executed now. responseBody is the serialized confirmation — the exact bytes stored for replay. */
        record Fresh(BookingConfirmation confirmation, String responseBody) implements BookingResult {}
        /** A previous execution's stored response, returned verbatim. */
        record Replayed(int statusCode, String responseBody) implements BookingResult {}
    }

    // control flow, not an error: txn 1 found the idempotency key already claimed
    private static final class KeyHeldSignal extends RuntimeException {
        private KeyHeldSignal() {
            super(null, null, false, false); // no stack trace; never leaves this class
        }
    }

    /** Keyless convenience: one attempt, no replay — the pre-idempotency behavior. */
    public BookingConfirmation book(long customerId, long eventId,
                                    List<Long> seatIds, List<StandingOrder> standing) {
        return ((BookingResult.Fresh) book(customerId, eventId, seatIds, standing, null)).confirmation();
    }

    public BookingResult book(long customerId, long eventId,
                              List<Long> seatIds, List<StandingOrder> standing,
                              String idempotencyKey) {
        if (idempotencyKey == null) {
            return executeIntent(customerId, eventId, seatIds, standing, null, null);
        }
        // why: the hash makes the KEY the identity of an intent, not of a request —
        // same key + same hash = retry (replay it), same key + different hash = bug (422)
        String requestHash = requestHash(customerId, eventId, seatIds, standing);
        long deadline = System.nanoTime() + replayWaitMs * 1_000_000L;

        while (true) {
            try {
                return executeIntent(customerId, eventId, seatIds, standing,
                        idempotencyKey, requestHash);
            } catch (KeyHeldSignal held) {
                var existing = jdbi.withHandle(h -> idempotency.find(h, idempotencyKey));
                if (existing.isEmpty()) {
                    continue; // the holder released it (failed attempt) — claim it fresh
                }
                if (!existing.get().requestHash().equals(requestHash)) {
                    throw new IdempotencyKeyReuseException(idempotencyKey);
                }
                if (existing.get().completed()) {
                    return new BookingResult.Replayed(
                            existing.get().statusCode(), existing.get().responseBody());
                }
                // in flight: the original is still charging. Wait for ITS outcome
                // rather than running the intent twice — that is the whole point.
                if (System.nanoTime() > deadline) {
                    throw new IdempotencyInFlightException(idempotencyKey);
                }
                sleepQuietly(40);
            }
        }
    }

    /**
     * The three-step checkout. The idempotency-key claim, when a key is present,
     * runs as the FIRST statement of the claim transaction: the key and the
     * inventory are claimed atomically, so a rolled-back claim frees the key with
     * no bookkeeping (in the db store; the memory store needs the explicit release).
     */
    private BookingResult executeIntent(long customerId, long eventId,
                                        List<Long> seatIds, List<StandingOrder> standing,
                                        String idempotencyKey, String requestHash) {
        // ----- txn 1: claim inventory, booking born PENDING ---------------------
        Claim claim;
        try {
            claim = jdbi.inTransaction(claimIsolation, handle -> {
                if (idempotencyKey != null
                        && !idempotency.tryClaim(handle, idempotencyKey, customerId, requestHash)) {
                    throw new KeyHeldSignal();
                }
                return claimInventory(handle, customerId, eventId, seatIds, standing);
            });
        } catch (KeyHeldSignal held) {
            throw held;
        } catch (RuntimeException e) {
            releaseKeyQuietly(idempotencyKey);
            throw translateClaimFailure(e);
        }

        // why: txn 1 is committed before the charge so no pooled DB connection is
        // held while waiting on an external service.
        PaymentGateway.ChargeResult charge;
        try {
            charge = gateway.charge(claim.total(), "booking-" + claim.bookingId());
        } catch (PaymentGatewayException e) {
            // NOTE: the idempotency key stays claimed. The gateway may have taken the
            // money after we hung up — the outcome is UNKNOWN, so retries get "in
            // flight", not a second charge. Resolving unknowns is reconciliation work.
            log.warn("gateway unreachable; booking {} left PENDING", claim.bookingId(), e);
            throw new PaymentUnavailableException(claim.bookingId(), e);
        }

        // ----- txn 2: settle ------------------------------------------------------
        if (charge.succeeded()) {
            BookingConfirmation confirmation = new BookingConfirmation(
                    claim.bookingId(), eventId, BookingStatus.CONFIRMED,
                    claim.seats().stream().map(SeatWithPrice::id).toList(),
                    claim.standing(), claim.total(), claim.createdAt());
            // serialized ONCE, here: these exact bytes are the response now and the
            // replay forever — stored in the same transaction that confirms the booking
            String responseBody = serialize(confirmation);
            jdbi.useTransaction(handle -> {
                payments.insert(handle, claim.bookingId(), claim.total(), "SUCCEEDED", charge.paymentId());
                bookings.updateStatus(handle, claim.bookingId(), BookingStatus.CONFIRMED);
                if (idempotencyKey != null) {
                    idempotency.storeResponse(handle, idempotencyKey, 201, responseBody, claim.bookingId());
                }
            });
            // why: logged after COMMIT — a booking is only news once it is durable.
            log.info("booking confirmed: bookingId={}, customerId={}, eventId={}, seats={}, standing={}, totalMinorUnits={}",
                    claim.bookingId(), customerId, eventId, confirmation.seatIds(), standing, claim.total());
            return new BookingResult.Fresh(confirmation, responseBody);
        }

        jdbi.useTransaction(handle -> {
            payments.insert(handle, claim.bookingId(), claim.total(), "DECLINED", charge.paymentId());
            bookings.updateStatus(handle, claim.bookingId(), BookingStatus.FAILED);
            if (!seatIds.isEmpty()) {
                seats.markAvailable(handle, seatIds);
            }
            bookings.deleteTicketLines(handle, claim.bookingId());
            if (idempotencyKey != null) {
                // declined = terminal, no money moved: un-burn the key so a retry
                // (say, after the customer fixes their card) is a fresh attempt
                idempotency.release(handle, idempotencyKey);
            }
        });
        log.info("booking failed (payment declined): bookingId={}, customerId={}, eventId={}",
                claim.bookingId(), customerId, eventId);
        throw new PaymentDeclinedException(claim.bookingId());
    }

    /** Canonical fingerprint of an intent: same inputs, same hash, order-independent. */
    private static String requestHash(long customerId, long eventId,
                                      List<Long> seatIds, List<StandingOrder> standing) {
        String canonical = customerId + "|" + eventId
                + "|seats=" + seatIds.stream().sorted().map(String::valueOf).collect(Collectors.joining(","))
                + "|standing=" + standing.stream()
                        .sorted(java.util.Comparator.comparingLong(StandingOrder::sectionId))
                        .map(order -> order.sectionId() + ":" + order.quantity())
                        .collect(Collectors.joining(","));
        return Tokens.sha256Hex(canonical);
    }

    private String serialize(BookingConfirmation confirmation) {
        try {
            return objectMapper.writeValueAsString(confirmation);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not serialize booking confirmation", e);
        }
    }

    private void releaseKeyQuietly(String idempotencyKey) {
        if (idempotencyKey != null) {
            jdbi.useHandle(handle -> idempotency.release(handle, idempotencyKey));
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis); // a parked virtual thread — waiting is cheap
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for an in-flight idempotent request", e);
        }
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
