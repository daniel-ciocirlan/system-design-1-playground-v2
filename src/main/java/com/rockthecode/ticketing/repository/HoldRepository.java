package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.Hold;
import com.rockthecode.ticketing.domain.StandingOrder;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** SQL only; executes against the handle it is given. */
public final class HoldRepository {

    private static final String SELECT = """
            select id, event_id, customer_id, status, expires_at, booking_id, created_at
            from holds
            """;

    public Hold insert(Handle handle, long eventId, long customerId, Instant expiresAt) {
        return handle.createQuery("""
                        insert into holds (event_id, customer_id, expires_at)
                        values (:eventId, :customerId, :expiresAt)
                        returning id, event_id, customer_id, status, expires_at, booking_id, created_at
                        """)
                .bind("eventId", eventId)
                .bind("customerId", customerId)
                .bind("expiresAt", expiresAt)
                .map(HoldRepository::mapHold)
                .one();
    }

    public void insertSeats(Handle handle, long holdId, List<Long> seatIds) {
        var batch = handle.prepareBatch("insert into hold_seats (hold_id, seat_id) values (:holdId, :seatId)");
        for (Long seatId : seatIds) {
            batch.bind("holdId", holdId).bind("seatId", seatId).add();
        }
        batch.execute();
    }

    public void insertStanding(Handle handle, long holdId, long sectionId, int quantity, int priceMinorUnits) {
        handle.createUpdate("""
                        insert into hold_standing (hold_id, section_id, quantity, price_minor_units)
                        values (:holdId, :sectionId, :quantity, :price)
                        """)
                .bind("holdId", holdId)
                .bind("sectionId", sectionId)
                .bind("quantity", quantity)
                .bind("price", priceMinorUnits)
                .execute();
    }

    public Optional<Hold> findById(Handle handle, long id) {
        return handle.createQuery(SELECT + " where id = :id")
                .bind("id", id)
                .map(HoldRepository::mapHold)
                .findOne();
    }

    /** Row-locked read — serializes concurrent confirms/releases of the same hold. */
    public Optional<Hold> findByIdForUpdate(Handle handle, long id) {
        return handle.createQuery(SELECT + " where id = :id for update")
                .bind("id", id)
                .map(HoldRepository::mapHold)
                .findOne();
    }

    /** The hold a mid-payment booking belongs to, if any. */
    public Optional<Hold> findByBookingId(Handle handle, long bookingId) {
        return handle.createQuery(SELECT + " where booking_id = :bookingId")
                .bind("bookingId", bookingId)
                .map(HoldRepository::mapHold)
                .findOne();
    }

    public List<Long> seatIds(Handle handle, long holdId) {
        return handle.createQuery("select seat_id from hold_seats where hold_id = :holdId order by seat_id")
                .bind("holdId", holdId)
                .mapTo(Long.class)
                .list();
    }

    public List<StandingLine> standingLines(Handle handle, long holdId) {
        return handle.createQuery("""
                        select section_id, quantity, price_minor_units
                        from hold_standing where hold_id = :holdId order by section_id
                        """)
                .bind("holdId", holdId)
                .map((rs, ctx) -> new StandingLine(
                        rs.getLong("section_id"), rs.getInt("quantity"), rs.getInt("price_minor_units")))
                .list();
    }

    public void updateStatus(Handle handle, long holdId, String status) {
        handle.createUpdate("update holds set status = :status where id = :id")
                .bind("status", status)
                .bind("id", holdId)
                .execute();
    }

    public void attachBooking(Handle handle, long holdId, long bookingId) {
        handle.createUpdate("update holds set booking_id = :bookingId where id = :id")
                .bind("bookingId", bookingId)
                .bind("id", holdId)
                .execute();
    }

    public void detachBooking(Handle handle, long holdId) {
        handle.createUpdate("update holds set booking_id = null where id = :id")
                .bind("id", holdId)
                .execute();
    }

    /** Line rows exist only while a hold is ACTIVE; leaving that state deletes them. */
    public void deleteLines(Handle handle, long holdId) {
        handle.createUpdate("delete from hold_seats where hold_id = :id").bind("id", holdId).execute();
        handle.createUpdate("delete from hold_standing where hold_id = :id").bind("id", holdId).execute();
    }

    /**
     * Expired, sweepable holds — skipping any that are mid-payment (booking attached;
     * those are the reconciler's job) and any locked by a concurrent confirm.
     */
    public List<Long> expiredHoldIds(Handle handle, int batchSize) {
        return handle.createQuery("""
                        select id from holds
                        where status = 'ACTIVE' and expires_at < now() and booking_id is null
                        order by expires_at
                        limit :batch
                        for update skip locked
                        """)
                .bind("batch", batchSize)
                .mapTo(Long.class)
                .list();
    }

    /** Live holds — the "how much inventory is currently spoken for?" gauge. */
    public long countActive(Handle handle) {
        return handle.createQuery(
                        "select count(*) from holds where status = 'ACTIVE' and expires_at > now()")
                .mapTo(Long.class)
                .one();
    }

    public record StandingLine(long sectionId, int quantity, int priceMinorUnits) {
        public StandingOrder asOrder() {
            return new StandingOrder(sectionId, quantity);
        }
    }

    private static Hold mapHold(java.sql.ResultSet rs, org.jdbi.v3.core.statement.StatementContext ctx)
            throws java.sql.SQLException {
        return new Hold(
                rs.getLong("id"),
                rs.getLong("event_id"),
                rs.getLong("customer_id"),
                rs.getString("status"),
                rs.getObject("expires_at", java.time.OffsetDateTime.class).toInstant(),
                rs.getObject("booking_id", Long.class),
                rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant());
    }
}
