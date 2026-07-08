package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.Booking;
import com.rockthecode.ticketing.domain.BookingStatus;
import com.rockthecode.ticketing.domain.CustomerBooking;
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

    /** New bookings are born PENDING; the checkout flow settles them. */
    public Inserted insert(Handle handle, long eventId, long customerId, long totalMinorUnits) {
        return handle.createQuery("""
                        insert into bookings (event_id, customer_id, total_minor_units)
                        values (:eventId, :customerId, :totalMinorUnits)
                        returning id, created_at
                        """)
                .bind("eventId", eventId)
                .bind("customerId", customerId)
                .bind("totalMinorUnits", totalMinorUnits)
                .map((rs, ctx) -> new Inserted(
                        rs.getLong("id"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .one();
    }

    public void updateStatus(Handle handle, long bookingId, BookingStatus status) {
        handle.createUpdate("update bookings set status = :status where id = :id")
                .bind("status", status.name())
                .bind("id", bookingId)
                .execute();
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

    // why: the naive decline path treats ticket lines as cart contents and deletes
    // them (the FAILED booking row + payment row remain as the record). S5 replaces
    // this with a proper state machine where lines are immutable facts.
    public void deleteTicketLines(Handle handle, long bookingId) {
        handle.createUpdate("delete from booking_seats where booking_id = :id").bind("id", bookingId).execute();
        handle.createUpdate("delete from standing_tickets where booking_id = :id").bind("id", bookingId).execute();
    }

    public List<CustomerBooking> listForCustomer(Handle handle, long customerId) {
        return handle.createQuery("""
                        select b.id, b.event_id, e.name as event_name, e.venue_name, e.starts_at,
                               b.status, b.total_minor_units, b.created_at,
                               (select count(*) from booking_seats bs where bs.booking_id = b.id) as seat_count,
                               (select count(*) from standing_tickets st where st.booking_id = b.id) as standing_count
                        from bookings b
                        join events e on e.id = b.event_id
                        where b.customer_id = :customerId
                        order by b.created_at desc, b.id desc
                        limit 100
                        """)
                .bind("customerId", customerId)
                .map((rs, ctx) -> new CustomerBooking(
                        rs.getLong("id"),
                        rs.getLong("event_id"),
                        rs.getString("event_name"),
                        rs.getString("venue_name"),
                        rs.getObject("starts_at", OffsetDateTime.class).toInstant(),
                        BookingStatus.valueOf(rs.getString("status")),
                        rs.getLong("total_minor_units"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                        rs.getInt("seat_count"),
                        rs.getInt("standing_count")))
                .list();
    }

    public Optional<Booking> findById(Handle handle, long id) {
        return handle.createQuery(
                        "select id, event_id, customer_id, status, total_minor_units, created_at from bookings where id = :id")
                .bind("id", id)
                .map((rs, ctx) -> new Booking(
                        rs.getLong("id"),
                        rs.getLong("event_id"),
                        rs.getLong("customer_id"),
                        BookingStatus.valueOf(rs.getString("status")),
                        rs.getLong("total_minor_units"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .findOne();
    }
}
