package com.rockthecode.ticketing.service;

import com.rockthecode.ticketing.cache.CacheClient;
import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.domain.Event;
import com.rockthecode.ticketing.domain.EventStatus;
import com.rockthecode.ticketing.domain.Hold;
import com.rockthecode.ticketing.domain.SeatStatus;
import com.rockthecode.ticketing.domain.SeatWithPrice;
import com.rockthecode.ticketing.domain.StandingOrder;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.HoldRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import com.rockthecode.ticketing.tenancy.TenantDatasources;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Holds: inventory ownership with a deadline. Taking a hold uses the same claim
 * mechanics as booking (guarded status transition + unique line index + ordered
 * section locks) because it protects the same invariants — a hold is a booking's
 * claim phase, promoted to a first-class fact the customer can sit on.
 */
public final class HoldService {

    private static final Logger log = LoggerFactory.getLogger(HoldService.class);

    private final Jdbi jdbi;
    private final CacheClient cache;
    private final ReadRouter reads;
    private final TenantDatasources tenants;
    private final EventRepository events;
    private final SeatRepository seats;
    private final SectionRepository sections;
    private final HoldRepository holds;
    private final TransactionIsolationLevel claimIsolation;
    private final Duration ttl;
    private final int sweepBatchSize;

    public HoldService(Jdbi jdbi, CacheClient cache, ReadRouter reads, TenantDatasources tenants,
                       EventRepository events, SeatRepository seats,
                       SectionRepository sections, HoldRepository holds,
                       TransactionIsolationLevel claimIsolation, Duration ttl, int sweepBatchSize) {
        this.jdbi = jdbi;
        this.cache = cache;
        this.reads = reads;
        this.tenants = tenants;
        this.events = events;
        this.seats = seats;
        this.sections = sections;
        this.holds = holds;
        this.claimIsolation = claimIsolation;
        this.ttl = ttl;
        this.sweepBatchSize = sweepBatchSize;
    }

    /** The response shape for hold endpoints. */
    public record HoldView(long holdId, long eventId, String status, Instant expiresAt,
                           List<Long> seatIds, List<StandingOrder> standing, long totalMinorUnits) {}

    public HoldView create(long customerId, long eventId, List<Long> seatIds, List<StandingOrder> standing) {
        Jdbi tenantDb = tenants.forEvent(eventId);
        Jdbi db = tenantDb != null ? tenantDb : jdbi;
        HoldView view;
        try {
            view = db.inTransaction(claimIsolation, handle ->
                    createInTxn(handle, customerId, eventId, seatIds, standing));
        } catch (RuntimeException e) {
            throw translateHoldFailure(e);
        }
        // a hold takes inventory off the public map as surely as a sale does
        cache.invalidate(EventService.availabilityKey(eventId), db == jdbi ? reads.mintToken() : null);
        return view;
    }

    private HoldView createInTxn(Handle handle, long customerId, long eventId,
                                 List<Long> seatIds, List<StandingOrder> standing) {
        Event event = events.findById(handle, eventId)
                .orElseThrow(() -> new NotFoundException("event " + eventId + " not found"));
        if (event.status() != EventStatus.ON_SALE) {
            throw new ConflictException("EVENT_NOT_ON_SALE",
                    "event " + eventId + " is not on sale (status: " + event.status() + ")");
        }

        long total = 0;
        if (!seatIds.isEmpty()) {
            List<SeatWithPrice> requested = seats.findByIdsWithPrice(handle, seatIds);
            InventoryChecks.rejectUnknownOrForeignSeats(eventId, seatIds, requested);
            for (SeatWithPrice seat : requested) {
                if (seat.status() == SeatStatus.SOLD) {
                    throw new ConflictException("SEAT_ALREADY_SOLD", "seat " + seat.id() + " is sold");
                }
                if (seat.status() == SeatStatus.HELD) {
                    throw new ConflictException("SEAT_ALREADY_HELD",
                            "seat " + seat.id() + " is held by someone else — it frees when their hold expires");
                }
                total += seat.priceMinorUnits();
            }
        }

        Map<Long, SectionRepository.SectionInfo> standingSections = Map.of();
        if (!standing.isEmpty()) {
            standingSections = InventoryChecks.validateStandingSections(handle, sections, eventId, standing);
            for (StandingOrder order : standing) {
                int capacity = standingSections.get(order.sectionId()).standingCapacity();
                // a hold competes with sold tickets AND with other live holds
                int taken = sections.countStandingSold(handle, order.sectionId())
                        + sections.countStandingHeld(handle, order.sectionId());
                if (order.quantity() > capacity - taken) {
                    throw new ConflictException("STANDING_SOLD_OUT",
                            "not enough standing capacity in section " + order.sectionId()
                                    + ": requested " + order.quantity() + ", remaining " + Math.max(0, capacity - taken));
                }
                total += (long) standingSections.get(order.sectionId()).priceMinorUnits() * order.quantity();
            }
        }

        if (!seatIds.isEmpty() && seats.markHeld(handle, seatIds) != seatIds.size()) {
            throw new ConflictException("BOOKING_CONFLICT",
                    "another claim raced yours; nothing was held — retry");
        }

        Hold hold = holds.insert(handle, eventId, customerId, Instant.now().plus(ttl));
        if (!seatIds.isEmpty()) {
            holds.insertSeats(handle, hold.id(), seatIds);
        }
        for (StandingOrder order : standing) {
            holds.insertStanding(handle, hold.id(), order.sectionId(), order.quantity(),
                    standingSections.get(order.sectionId()).priceMinorUnits());
        }
        log.info("hold created: holdId={}, customerId={}, eventId={}, seats={}, standing={}, expiresAt={}",
                hold.id(), customerId, eventId, seatIds, standing, hold.expiresAt());
        return new HoldView(hold.id(), eventId, hold.status(), hold.expiresAt(), seatIds, standing, total);
    }

    /** Releasing an already-released/expired hold is a no-op — DELETE is idempotent. */
    public void release(long customerId, long holdId) {
        Jdbi db = tenants.ownerOfRow("holds", holdId);
        Long releasedEventId = db.inTransaction(handle -> {
            Hold hold = holds.findByIdForUpdate(handle, holdId)
                    .orElseThrow(() -> new NotFoundException("hold " + holdId + " not found"));
            if (hold.customerId() != customerId) {
                // why: 404, not 403 — don't confirm other people's hold ids exist
                throw new NotFoundException("hold " + holdId + " not found");
            }
            switch (hold.status()) {
                case "RELEASED", "EXPIRED" -> { /* already gone — idempotent */ }
                case "CONFIRMED" -> throw new ConflictException("HOLD_NOT_ACTIVE",
                        "hold " + holdId + " was already confirmed into a booking");
                default -> {
                    if (hold.bookingId() != null) {
                        throw new ConflictException("CONFIRM_IN_FLIGHT",
                                "hold " + holdId + " has a payment in flight; its outcome decides what happens");
                    }
                    seats.releaseHeldSeats(handle, holdId);
                    holds.deleteLines(handle, holdId);
                    holds.updateStatus(handle, holdId, "RELEASED");
                    log.info("hold released: holdId={}, customerId={}", holdId, customerId);
                    return hold.eventId(); // inventory came back — the map changed
                }
            }
            return null;
        });
        if (releasedEventId != null) {
            cache.invalidate(EventService.availabilityKey(releasedEventId), db == jdbi ? reads.mintToken() : null);
        }
    }

    private record SweepOutcome(int released, List<Long> eventIds) {}

    /**
     * One sweep pass: expired ACTIVE holds (payment-free ones — a hold mid-payment
     * belongs to the reconciler) give their inventory back. Returns holds released.
     */
    public int sweepExpired() {
        int released = 0;
        // every data plane sweeps its own expired holds (S11): the second clock
        // multiplies by the number of tenant databases
        for (Jdbi db : tenants.all()) {
            SweepOutcome outcome = db.inTransaction(handle -> {
                List<Long> expired = holds.expiredHoldIds(handle, sweepBatchSize);
                for (long holdId : expired) {
                    seats.releaseHeldSeats(handle, holdId);
                    holds.deleteLines(handle, holdId);
                    holds.updateStatus(handle, holdId, "EXPIRED");
                }
                if (expired.isEmpty()) {
                    return new SweepOutcome(0, List.of());
                }
                log.info("hold sweep: released {} expired hold(s): {}", expired.size(), expired);
                List<Long> eventIds = handle.createQuery(
                                "select distinct event_id from holds where id in (<ids>)")
                        .bindList("ids", expired)
                        .mapTo(Long.class).list();
                return new SweepOutcome(expired.size(), eventIds);
            });
            // the second clock frees inventory too, so it invalidates too — post-commit
            // (one floor mint covers the whole batch: it is >= every commit in it)
            String floor = (outcome.eventIds().isEmpty() || db != jdbi) ? null : reads.mintToken();
            for (long eventId : outcome.eventIds()) {
                cache.invalidate(EventService.availabilityKey(eventId), floor);
            }
            released += outcome.released();
        }
        return released;
    }

    /** 40001/40P01 = raced, retry; 23505 = the hold_seats unique index found another holder. */
    private static RuntimeException translateHoldFailure(RuntimeException e) {
        String sqlState = sqlStateOf(e);
        if ("40001".equals(sqlState) || "40P01".equals(sqlState)) {
            return new ConflictException("BOOKING_CONFLICT",
                    "another claim raced yours; nothing was held — retry");
        }
        if ("23505".equals(sqlState)) {
            return new ConflictException("SEAT_ALREADY_HELD",
                    "someone else holds one of these seats — it frees when their hold expires");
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
}
