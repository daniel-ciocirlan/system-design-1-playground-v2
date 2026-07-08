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
        return handle.createQuery("""
                        select sec.id as section_id, sec.name as section_name,
                               r.id as row_id, r.label as row_label,
                               s.id as seat_id, s.seat_number, s.pricing_tier_id, s.status
                        from seats s
                        join seat_rows r on r.id = s.row_id
                        join sections sec on sec.id = r.section_id
                        where s.event_id = :eventId
                        order by sec.id, r.id, s.seat_number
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
                        select s.id, s.event_id, s.seat_number, s.status, s.pricing_tier_id, t.price_minor_units
                        from seats s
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
     * Blindly flips the given seats to SOLD.
     * why: deliberately NOT guarded with "and status = 'AVAILABLE'". S0's booking is a
     * naive check-then-write; the race this opens (two transactions both passing the
     * availability check, both landing here) is the raw material for a later station.
     */
    public int markSold(Handle handle, List<Long> seatIds) {
        return handle.createUpdate("update seats set status = 'SOLD' where id in (<seatIds>)")
                .bindList("seatIds", seatIds)
                .execute();
    }

    /** Releases claimed seats after a declined payment (naive blind write, like markSold). */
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
