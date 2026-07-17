package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.SeatStatus;
import com.rockthecode.ticketing.domain.SeatWithPrice;
import org.jdbi.v3.core.Handle;

import java.util.List;

/** SQL only; executes against the handle it is given. */
public final class SeatRepository {

    /** One flat row of the seat map; the service layer folds these into the nested read model. */
    public record AvailabilityRow(
            long sectionId,
            String sectionName,
            long rowId,
            String rowLabel,
            long seatId,
            int seatNumber,
            long pricingTierId,
            SeatStatus status
    ) {}

    public List<AvailabilityRow> availabilityRows(Handle handle, long eventId) {
        // per-event seat state joined back to the venue template for geometry;
        // section_id is the per-event section row (the id the booking API uses)
        return handle.createQuery("""
                        select sec.id as section_id, vsec.name as section_name,
                               vr.id as row_id, vr.label as row_label,
                               s.id as seat_id, vseat.seat_number, s.pricing_tier_id, s.status
                        from seats s
                        join venue_seats vseat on vseat.id = s.venue_seat_id
                        join venue_rows vr on vr.id = vseat.venue_row_id
                        join venue_sections vsec on vsec.id = vr.venue_section_id
                        join sections sec on sec.event_id = s.event_id
                                         and sec.venue_section_id = vsec.id
                        where s.event_id = :eventId
                        order by sec.id, vr.id, vseat.seat_number
                        """)
                .bind("eventId", eventId)
                .map((rs, ctx) -> new AvailabilityRow(
                        rs.getLong("section_id"),
                        rs.getString("section_name"),
                        rs.getLong("row_id"),
                        rs.getString("row_label"),
                        rs.getLong("seat_id"),
                        rs.getInt("seat_number"),
                        rs.getLong("pricing_tier_id"),
                        SeatStatus.valueOf(rs.getString("status"))))
                .list();
    }

    public List<SeatWithPrice> findByIdsWithPrice(Handle handle, List<Long> seatIds) {
        return handle.createQuery("""
                        select s.id, s.event_id, vseat.seat_number, s.status, s.pricing_tier_id, t.price_minor_units
                        from seats s
                        join venue_seats vseat on vseat.id = s.venue_seat_id
                        join pricing_tiers t on t.id = s.pricing_tier_id
                        where s.id in (<seatIds>)
                        order by s.id
                        """)
                .bindList("seatIds", seatIds)
                .map((rs, ctx) -> new SeatWithPrice(
                        rs.getLong("id"),
                        rs.getLong("event_id"),
                        rs.getInt("seat_number"),
                        SeatStatus.valueOf(rs.getString("status")),
                        rs.getLong("pricing_tier_id"),
                        rs.getInt("price_minor_units")))
                .list();
    }

    /**
     * Marks AVAILABLE seats SOLD — guarded, and the caller must check the count.
     * why: since holds exist, a seat can be owned WITHOUT a booking_seats row
     * (HELD), so the unique index alone no longer polices every competitor; the
     * status transition itself must be conditional.
     */
    public int markSold(Handle handle, List<Long> seatIds) {
        return handle.createUpdate(
                        "update seats set status = 'SOLD' where id in (<seatIds>) and status = 'AVAILABLE'")
                .bindList("seatIds", seatIds)
                .execute();
    }

    /** Guarded AVAILABLE -> HELD transition for a new hold; caller checks the count. */
    public int markHeld(Handle handle, List<Long> seatIds) {
        return handle.createUpdate(
                        "update seats set status = 'HELD' where id in (<seatIds>) and status = 'AVAILABLE'")
                .bindList("seatIds", seatIds)
                .execute();
    }

    /** Ownership transfer at confirm time: this hold's HELD seats become SOLD. */
    public int sellHeldSeats(Handle handle, long holdId) {
        return handle.createUpdate("""
                        update seats set status = 'SOLD'
                        where status = 'HELD'
                          and id in (select seat_id from hold_seats where hold_id = :holdId)
                        """)
                .bind("holdId", holdId)
                .execute();
    }

    /** Release at expiry/cancel: this hold's HELD seats go back on sale. */
    public int releaseHeldSeats(Handle handle, long holdId) {
        return handle.createUpdate("""
                        update seats set status = 'AVAILABLE'
                        where status = 'HELD'
                          and id in (select seat_id from hold_seats where hold_id = :holdId)
                        """)
                .bind("holdId", holdId)
                .execute();
    }

    /** Releases claimed seats after a declined payment. */
    public int markAvailable(Handle handle, List<Long> seatIds) {
        return handle.createUpdate("update seats set status = 'AVAILABLE' where id in (<seatIds>)")
                .bindList("seatIds", seatIds)
                .execute();
    }

    public int countByStatus(Handle handle, long eventId, SeatStatus status) {
        return handle.createQuery(
                        "select count(*) from seats where event_id = :eventId and status = :status")
                .bind("eventId", eventId)
                .bind("status", status.name())
                .mapTo(Integer.class)
                .one();
    }
}
