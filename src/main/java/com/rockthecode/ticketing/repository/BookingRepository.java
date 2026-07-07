package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.Booking;
import com.rockthecode.ticketing.domain.SeatWithPrice;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.PreparedBatch;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/** SQL only; executes against the handle it is given. */
public final class BookingRepository {

    /** The generated identity of a freshly inserted booking. */
    public record Inserted(long id, Instant createdAt) {}

    public Inserted insert(Handle handle, long eventId, String customerName, long totalMinorUnits) {
        return handle.createQuery("""
                        insert into bookings (event_id, customer_name, total_minor_units)
                        values (:eventId, :customerName, :totalMinorUnits)
                        returning id, created_at
                        """)
                .bind("eventId", eventId)
                .bind("customerName", customerName)
                .bind("totalMinorUnits", totalMinorUnits)
                .map((rs, ctx) -> new Inserted(
                        rs.getLong("id"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .one();
    }

    /** Records the per-seat price at time of sale, so later price changes don't rewrite history. */
    public void insertSeats(Handle handle, long bookingId, List<SeatWithPrice> seats) {
        PreparedBatch batch = handle.prepareBatch(
                "insert into booking_seats (booking_id, seat_id, price_minor_units) values (:bookingId, :seatId, :price)");
        for (SeatWithPrice seat : seats) {
            batch.bind("bookingId", bookingId)
                    .bind("seatId", seat.id())
                    .bind("price", seat.priceMinorUnits())
                    .add();
        }
        batch.execute();
    }

    /** One row per standing ticket, priced at time of sale — mirrors booking_seats. */
    public void insertStandingTickets(Handle handle, long bookingId, long sectionId,
                                      int quantity, int priceMinorUnits) {
        PreparedBatch batch = handle.prepareBatch(
                "insert into standing_tickets (booking_id, section_id, price_minor_units) values (:bookingId, :sectionId, :price)");
        for (int i = 0; i < quantity; i++) {
            batch.bind("bookingId", bookingId)
                    .bind("sectionId", sectionId)
                    .bind("price", priceMinorUnits)
                    .add();
        }
        batch.execute();
    }

    public Optional<Booking> findById(Handle handle, long id) {
        return handle.createQuery(
                        "select id, event_id, customer_name, total_minor_units, created_at from bookings where id = :id")
                .bind("id", id)
                .map((rs, ctx) -> new Booking(
                        rs.getLong("id"),
                        rs.getLong("event_id"),
                        rs.getString("customer_name"),
                        rs.getLong("total_minor_units"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .findOne();
    }
}
