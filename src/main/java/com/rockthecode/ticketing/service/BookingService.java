package com.rockthecode.ticketing.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.auth.Tokens;
import com.rockthecode.ticketing.domain.BookingConfirmation;
import com.rockthecode.ticketing.domain.BookingStatus;
import com.rockthecode.ticketing.cache.CacheClient;
import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.idempotency.IdempotencyStore;
import com.rockthecode.ticketing.domain.CustomerBooking;
import com.rockthecode.ticketing.domain.Event;
import com.rockthecode.ticketing.domain.EventStatus;
import com.rockthecode.ticketing.domain.SeatStatus;
import com.rockthecode.ticketing.domain.SeatWithPrice;
import com.rockthecode.ticketing.domain.Hold;
import com.rockthecode.ticketing.domain.StandingOrder;
import com.rockthecode.ticketing.payment.PaymentGateway;
import com.rockthecode.ticketing.payment.PaymentGatewayException;
import com.rockthecode.ticketing.repository.BookingRepository;
import com.rockthecode.ticketing.repository.HoldRepository;
import com.rockthecode.ticketing.repository.OutboxRepository;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.PaymentRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import com.rockthecode.ticketing.tenancy.TenantDatasources;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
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
    private final ReadRouter reads;
    private final CacheClient cache;
    private final TenantDatasources tenants;
    private final EventRepository events;
    private final SeatRepository seats;
    private final SectionRepository sections;
    private final BookingRepository bookings;
    private final PaymentRepository payments;
    private final HoldRepository holds;
    private final OutboxRepository outbox;
    private final PaymentGateway gateway;
    private final TransactionIsolationLevel claimIsolation;
    private final IdempotencyStore idempotency;
    private final ObjectMapper objectMapper;
    // how long a duplicate request waits for the original's outcome before giving
    // up with 409 IN_FLIGHT — must exceed the gateway's worst case (timeout + margin)
    private final long replayWaitMs;

    public BookingService(Jdbi jdbi, ReadRouter reads, CacheClient cache, TenantDatasources tenants,
                          EventRepository events, SeatRepository seats,
                          SectionRepository sections, BookingRepository bookings,
                          PaymentRepository payments, HoldRepository holds, OutboxRepository outbox,
                          PaymentGateway gateway,
                          TransactionIsolationLevel claimIsolation,
                          IdempotencyStore idempotency, ObjectMapper objectMapper,
                          long replayWaitMs) {
        this.jdbi = jdbi;
        this.reads = reads;
        this.cache = cache;
        this.tenants = tenants;
        this.events = events;
        this.seats = seats;
        this.sections = sections;
        this.bookings = bookings;
        this.payments = payments;
        this.holds = holds;
        this.outbox = outbox;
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
        // one routing decision per intent: an extracted tenant's booking — key,
        // claim, charge bookkeeping, settle — lives entirely in ITS database
        Jdbi db = dbForEvent(eventId);
        if (idempotencyKey == null) {
            return executeIntent(db, customerId, eventId, seatIds, standing, null, null);
        }
        // why: the hash makes the KEY the identity of an intent, not of a request —
        // same key + same hash = retry (replay it), same key + different hash = bug (422)
        String requestHash = requestHash(customerId, eventId, seatIds, standing);
        long deadline = System.nanoTime() + replayWaitMs * 1_000_000L;

        while (true) {
            try {
                return executeIntent(db, customerId, eventId, seatIds, standing,
                        idempotencyKey, requestHash);
            } catch (KeyHeldSignal held) {
                var existing = db.withHandle(h -> idempotency.find(h, idempotencyKey));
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
    private BookingResult executeIntent(Jdbi db, long customerId, long eventId,
                                        List<Long> seatIds, List<StandingOrder> standing,
                                        String idempotencyKey, String requestHash) {
        // ----- txn 1: claim inventory, booking born PENDING ---------------------
        Claim claim;
        try {
            claim = db.inTransaction(claimIsolation, handle -> {
                if (idempotencyKey != null
                        && !idempotency.tryClaim(handle, idempotencyKey, customerId, requestHash)) {
                    throw new KeyHeldSignal();
                }
                Claim claimed = claimInventory(handle, customerId, eventId, seatIds, standing);
                if (idempotencyKey != null) {
                    // links key -> booking so a stuck PENDING can be traced back to
                    // the key holding it (the reconciler's job)
                    idempotency.recordBooking(handle, idempotencyKey, claimed.bookingId());
                }
                return claimed;
            });
        } catch (KeyHeldSignal held) {
            throw held;
        } catch (RuntimeException e) {
            releaseKeyQuietly(db, idempotencyKey);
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
            db.useTransaction(handle -> {
                payments.insert(handle, claim.bookingId(), claim.total(), "SUCCEEDED", charge.paymentId());
                bookings.updateStatus(handle, claim.bookingId(), BookingStatus.CONFIRMED);
                if (idempotencyKey != null) {
                    idempotency.storeResponse(handle, idempotencyKey, 201, responseBody, claim.bookingId());
                }
                enqueueBookingCreated(handle, confirmation, customerId);
            });
            // why: logged after COMMIT — a booking is only news once it is durable.
            log.info("booking confirmed: bookingId={}, customerId={}, eventId={}, seats={}, standing={}, totalMinorUnits={}",
                    claim.bookingId(), customerId, eventId, confirmation.seatIds(), standing, claim.total());
            // invalidation rides AFTER the commit, never inside it: the cache must
            // not learn about a sale the transaction could still roll back
            cache.invalidate(EventService.availabilityKey(eventId), floorFor(db));
            return new BookingResult.Fresh(confirmation, responseBody);
        }

        db.useTransaction(handle -> {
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
        cache.invalidate(EventService.availabilityKey(eventId), floorFor(db));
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

    private void releaseKeyQuietly(Jdbi db, String idempotencyKey) {
        if (idempotencyKey != null) {
            db.useHandle(handle -> idempotency.release(handle, idempotencyKey));
        }
    }

    /** The event's home: an extracted tenant's own database, or the shared plane. */
    private Jdbi dbForEvent(long eventId) {
        Jdbi tenantDb = tenants.forEvent(eventId);
        return tenantDb != null ? tenantDb : jdbi;
    }

    /** A cache freshness floor only means something on the shared plane (S9's WAL); tenant DBs are singular. */
    private String floorFor(Jdbi db) {
        return db == jdbi ? reads.mintToken() : null;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis); // a parked virtual thread — waiting is cheap
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for an in-flight idempotent request", e);
        }
    }

    // a plain read, so it is routed like one — "my bookings" is exactly the page
    // a customer opens right after paying, which is why S9 cares about it.
    // Since S11 it is also a SCATTER-GATHER: an extracted tenant's bookings live
    // in its own database, so "everything this customer bought" is a
    // cross-plane question — the quiet, permanent cost of splitting data.
    public List<CustomerBooking> bookingsForCustomer(long customerId, String consistencyToken) {
        List<CustomerBooking> merged = new java.util.ArrayList<>(
                reads.read(consistencyToken, handle -> bookings.listForCustomer(handle, customerId)));
        for (Jdbi tenantDb : tenants.extracted()) {
            merged.addAll(tenantDb.withHandle(handle -> bookings.listForCustomer(handle, customerId)));
        }
        merged.sort(java.util.Comparator.comparing(CustomerBooking::createdAt).reversed());
        return List.copyOf(merged);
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
            InventoryChecks.rejectUnknownOrForeignSeats(eventId, seatIds, requestedSeats);
            List<Long> alreadySold = requestedSeats.stream()
                    .filter(seat -> seat.status() == SeatStatus.SOLD)
                    .map(SeatWithPrice::id)
                    .toList();
            if (!alreadySold.isEmpty()) {
                throw new ConflictException("SEAT_ALREADY_SOLD", "seats already sold: " + alreadySold);
            }
            List<Long> held = requestedSeats.stream()
                    .filter(seat -> seat.status() == SeatStatus.HELD)
                    .map(SeatWithPrice::id)
                    .toList();
            if (!held.isEmpty()) {
                throw new ConflictException("SEAT_ALREADY_HELD",
                        "seats held by someone else: " + held + " — they free when the hold expires");
            }
        }

        Map<Long, SectionRepository.SectionInfo> standingSections = Map.of();
        if (!standing.isEmpty()) {
            standingSections = InventoryChecks.validateStandingSections(handle, sections, eventId, standing);
            for (StandingOrder order : standing) {
                int capacity = standingSections.get(order.sectionId()).standingCapacity();
                // sold tickets AND live holds both consume capacity
                int taken = sections.countStandingSold(handle, order.sectionId())
                        + sections.countStandingHeld(handle, order.sectionId());
                int remaining = capacity - taken;
                if (order.quantity() > remaining) {
                    throw new ConflictException("STANDING_SOLD_OUT",
                            "not enough standing capacity in section " + order.sectionId()
                                    + ": requested " + order.quantity() + ", remaining " + Math.max(0, remaining));
                }
            }
        }

        // guarded transition + count check: a HELD seat has an owner but no
        // booking_seats row, so the unique index alone can't police this race
        if (!seatIds.isEmpty() && seats.markSold(handle, seatIds) != seatIds.size()) {
            throw new ConflictException("BOOKING_CONFLICT",
                    "another claim raced yours; nothing was charged — retry");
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

    // ------------------------------------------------------------------------
    // Hold confirmation: the hold owns the inventory; confirming charges the
    // customer and transfers ownership hold -> booking atomically in the settle
    // transaction. The hold id is the intent's identity — confirm is naturally
    // idempotent through the hold's lifecycle, no header needed.
    // ------------------------------------------------------------------------

    public BookingConfirmation confirmHold(long customerId, long holdId) {
        // an id-only entry point: first find which plane owns this hold (S11)
        Jdbi db = tenants.ownerOfRow("holds", holdId);
        // ----- txn 1: lock the hold, vet it, attach a PENDING booking -----------
        ConfirmClaim claim = db.inTransaction(claimIsolation, handle ->
                startConfirm(handle, customerId, holdId));
        if (claim.alreadyConfirmed() != null) {
            return claim.alreadyConfirmed(); // replay: same hold, same booking
        }

        PaymentGateway.ChargeResult charge;
        try {
            charge = gateway.charge(claim.total(), "booking-" + claim.bookingId());
        } catch (PaymentGatewayException e) {
            // hold keeps its booking_id: this hold is now mid-payment with an UNKNOWN
            // outcome — the reconciler owns it; the sweeper must not touch it
            log.warn("gateway unreachable; hold {} left mid-confirm, booking {} PENDING",
                    holdId, claim.bookingId(), e);
            throw new PaymentUnavailableException(claim.bookingId(), e);
        }

        // ----- txn 2: settle --------------------------------------------------
        if (charge.succeeded()) {
            BookingConfirmation confirmation = db.inTransaction(handle ->
                    completeConfirm(handle, holdId, claim, charge.paymentId(), customerId));
            log.info("hold confirmed: holdId={}, bookingId={}, customerId={}, totalMinorUnits={}",
                    holdId, claim.bookingId(), customerId, claim.total());
            cache.invalidate(EventService.availabilityKey(claim.eventId()), floorFor(db));
            return confirmation;
        }

        db.useTransaction(handle -> {
            payments.insert(handle, claim.bookingId(), claim.total(), "DECLINED", charge.paymentId());
            bookings.updateStatus(handle, claim.bookingId(), BookingStatus.FAILED);
            // the hold survives a decline: seats stay HELD, the customer can fix
            // their card and confirm again inside their TTL window
            holds.detachBooking(handle, holdId);
        });
        log.info("hold confirm declined: holdId={}, bookingId={}", holdId, claim.bookingId());
        throw new PaymentDeclinedException(claim.bookingId());
    }

    private record ConfirmClaim(long bookingId, long total, java.time.Instant createdAt,
                                long eventId, List<SeatWithPrice> seats,
                                List<HoldRepository.StandingLine> standing,
                                BookingConfirmation alreadyConfirmed) {}

    private ConfirmClaim startConfirm(Handle handle, long customerId, long holdId) {
        Hold hold = holds.findByIdForUpdate(handle, holdId)
                .orElseThrow(() -> new NotFoundException("hold " + holdId + " not found"));
        if (hold.customerId() != customerId) {
            throw new NotFoundException("hold " + holdId + " not found");
        }
        if ("CONFIRMED".equals(hold.status())) {
            // natural idempotency: re-confirming returns the booking this hold became
            return new ConfirmClaim(0, 0, null, 0, List.of(), List.of(),
                    confirmationFor(handle, hold.bookingId()));
        }
        if (!hold.active()) {
            throw new ConflictException("HOLD_NOT_ACTIVE",
                    "hold " + holdId + " is " + hold.status() + " — take a new hold");
        }
        if (hold.expired(java.time.Instant.now())) {
            throw new ConflictException("HOLD_NOT_ACTIVE",
                    "hold " + holdId + " expired at " + hold.expiresAt() + " — take a new hold");
        }
        if (hold.bookingId() != null) {
            throw new ConflictException("CONFIRM_IN_FLIGHT",
                    "hold " + holdId + " already has a payment in flight; retry shortly for its outcome");
        }

        List<Long> seatIds = holds.seatIds(handle, holdId);
        List<SeatWithPrice> heldSeats = seatIds.isEmpty()
                ? List.of()
                : seats.findByIdsWithPrice(handle, seatIds);
        List<HoldRepository.StandingLine> standingLines = holds.standingLines(handle, holdId);
        long total = heldSeats.stream().mapToLong(SeatWithPrice::priceMinorUnits).sum()
                + standingLines.stream().mapToLong(line -> (long) line.priceMinorUnits() * line.quantity()).sum();

        BookingRepository.Inserted inserted = bookings.insert(handle, hold.eventId(), customerId, total);
        holds.attachBooking(handle, holdId, inserted.id());
        return new ConfirmClaim(inserted.id(), total, inserted.createdAt(), hold.eventId(),
                heldSeats, standingLines, null);
    }

    /** The ownership transfer, in one transaction: HELD seats become SOLD, lines move, hold closes. */
    private BookingConfirmation completeConfirm(Handle handle, long holdId, ConfirmClaim claim,
                                                String paymentId, long customerId) {
        payments.insert(handle, claim.bookingId(), claim.total(), "SUCCEEDED", paymentId);
        if (!claim.seats().isEmpty()) {
            seats.sellHeldSeats(handle, holdId);
            bookings.insertSeats(handle, claim.bookingId(), claim.seats());
        }
        for (HoldRepository.StandingLine line : claim.standing()) {
            bookings.insertStandingTickets(handle, claim.bookingId(), line.sectionId(),
                    line.quantity(), line.priceMinorUnits());
        }
        bookings.updateStatus(handle, claim.bookingId(), BookingStatus.CONFIRMED);
        holds.deleteLines(handle, holdId);
        holds.updateStatus(handle, holdId, "CONFIRMED");
        BookingConfirmation confirmation = new BookingConfirmation(claim.bookingId(), claim.eventId(), BookingStatus.CONFIRMED,
                claim.seats().stream().map(SeatWithPrice::id).toList(),
                claim.standing().stream().map(HoldRepository.StandingLine::asOrder).toList(),
                claim.total(), claim.createdAt());
        enqueueBookingCreated(handle, confirmation, customerId);
        return confirmation;
    }

    // ------------------------------------------------------------------------
    // Reconciliation: PENDING bookings are unresolved money. Old enough ones get
    // their truth from the gateway's own ledger — the only party that knows —
    // and are settled the way the request path would have settled them.
    // ------------------------------------------------------------------------

    /** One reconciliation pass. Returns how many stuck bookings were resolved. */
    public int reconcilePending(long olderThanMs, int batch) {
        int resolved = 0;
        // every data plane holds its own unresolved money — the second clock
        // multiplies by the number of tenant databases (S11's quiet ops cost)
        for (Jdbi db : tenants.all()) {
            List<Long> stale = db.withHandle(handle -> bookings.stalePendingIds(handle, olderThanMs, batch));
            for (long bookingId : stale) {
                try {
                    if (reconcileOne(db, bookingId)) {
                        resolved++;
                    }
                } catch (PaymentGatewayException e) {
                    // can't ask the gateway right now — the unknowns stay unknowns; next sweep retries
                    log.warn("reconcile: gateway unavailable while asking about booking {}; deferring", bookingId);
                    return resolved;
                } catch (RuntimeException e) {
                    log.error("reconcile: booking {} pass failed", bookingId, e);
                }
            }
        }
        return resolved;
    }

    private boolean reconcileOne(Jdbi db, long bookingId) {
        // why: the gateway is asked OUTSIDE any transaction — never hold a pooled
        // connection on someone else's computer (the same rule as the charge itself)
        var charge = gateway.lookupCharge("booking-" + bookingId);

        Long settledEventId = db.inTransaction(handle -> {
            // FOR UPDATE: the twin replica's reconciler may hold this same booking —
            // whoever locks second must re-read the OUTCOME, not the stale scan
            var booking = bookings.findByIdForUpdate(handle, bookingId).orElse(null);
            if (booking == null || booking.status() != BookingStatus.PENDING) {
                return null; // someone settled it between our scan and now — fine
            }
            var hold = holds.findByBookingId(handle, bookingId);

            if (charge.isPresent() && charge.get().succeeded()) {
                // money moved: finish what the request path never got to finish
                payments.insert(handle, bookingId, booking.totalMinorUnits(), "SUCCEEDED",
                        charge.get().paymentId());
                if (hold.isPresent()) {
                    long holdId = hold.get().id();
                    List<Long> heldSeatIds = holds.seatIds(handle, holdId);
                    if (!heldSeatIds.isEmpty()) {
                        seats.sellHeldSeats(handle, holdId);
                        bookings.insertSeats(handle, bookingId, seats.findByIdsWithPrice(handle, heldSeatIds));
                    }
                    for (HoldRepository.StandingLine line : holds.standingLines(handle, holdId)) {
                        bookings.insertStandingTickets(handle, bookingId, line.sectionId(),
                                line.quantity(), line.priceMinorUnits());
                    }
                    holds.deleteLines(handle, holdId);
                    holds.updateStatus(handle, holdId, "CONFIRMED");
                }
                bookings.updateStatus(handle, bookingId, BookingStatus.CONFIRMED);
                completeIdempotencyKey(handle, bookingId);
                enqueueBookingCreated(handle, confirmationFor(handle, bookingId), booking.customerId());
                log.info("reconciled booking {}: gateway says SUCCEEDED — confirmed", bookingId);
            } else {
                // DECLINED, or the gateway has no record: no money moved — release everything
                if (charge.isPresent()) {
                    payments.insert(handle, bookingId, booking.totalMinorUnits(), "DECLINED",
                            charge.get().paymentId());
                }
                bookings.updateStatus(handle, bookingId, BookingStatus.FAILED);
                if (hold.isPresent()) {
                    // the hold gets its inventory back implicitly: seats never left
                    // HELD; expiry (or the customer) decides what happens next
                    holds.detachBooking(handle, hold.get().id());
                } else {
                    List<Long> bookedSeatIds = bookings.seatIdsOf(handle, bookingId);
                    if (!bookedSeatIds.isEmpty()) {
                        seats.markAvailable(handle, bookedSeatIds);
                    }
                    bookings.deleteTicketLines(handle, bookingId);
                }
                idempotency.keyForBooking(handle, bookingId)
                        .ifPresent(key -> idempotency.release(handle, key));
                log.info("reconciled booking {}: gateway has {} — failed and released", bookingId,
                        charge.isPresent() ? "a DECLINED charge" : "no record of a charge");
            }
            return booking.eventId();
        });
        if (settledEventId == null) {
            return false;
        }
        // the second clock changed the map too — it invalidates like any writer
        cache.invalidate(EventService.availabilityKey(settledEventId), floorFor(db));
        return true;
    }

    /** The announcement rides the settle transaction: fact and "tell the partner" commit together. */
    private void enqueueBookingCreated(Handle handle, BookingConfirmation confirmation, long customerId) {
        record BookingCreatedEvent(String type, long bookingId, long eventId, long customerId,
                                   long totalMinorUnits, java.time.Instant createdAt) {}
        String payload;
        try {
            payload = objectMapper.writeValueAsString(new BookingCreatedEvent("booking.created",
                    confirmation.bookingId(), confirmation.eventId(), customerId,
                    confirmation.totalMinorUnits(), confirmation.createdAt()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not serialize webhook payload", e);
        }
        // the trace thread crosses the async boundary here: whatever id this thread is
        // logging under (a request's, or a sweep pass's) is stamped onto the row, so
        // the eventual delivery can log — and send — the same id
        outbox.insertForAllWebhooks(handle, "booking.created", payload,
                org.slf4j.MDC.get("correlationId"));
    }

    /** A reconciled success also completes its idempotency key: retries replay it from now on. */
    private void completeIdempotencyKey(Handle handle, long bookingId) {
        idempotency.keyForBooking(handle, bookingId).ifPresent(key ->
                idempotency.storeResponse(handle, key, 201,
                        serialize(confirmationFor(handle, bookingId)), bookingId));
    }

    /** Rebuilds the confirmation a CONFIRMED hold's booking originally produced. */
    private BookingConfirmation confirmationFor(Handle handle, long bookingId) {
        var booking = bookings.findById(handle, bookingId)
                .orElseThrow(() -> new IllegalStateException("confirmed hold points at missing booking " + bookingId));
        return new BookingConfirmation(booking.id(), booking.eventId(), booking.status(),
                bookings.seatIdsOf(handle, bookingId),
                bookings.standingOrdersOf(handle, bookingId),
                booking.totalMinorUnits(), booking.createdAt());
    }
}
