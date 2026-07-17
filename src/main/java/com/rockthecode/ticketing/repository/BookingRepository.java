package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.Booking;
import com.rockthecode.ticketing.domain.BookingStatus;
import com.rockthecode.ticketing.domain.CustomerBooking;
import com.rockthecode.ticketing.domain.SeatWithPrice;
import com.rockthecode.ticketing.domain.StandingOrder;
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

    /** Declined checkout: the ticket lines go; the FAILED booking + payment row remain as the record. */
    public void deleteTicketLines(Handle handle, long bookingId) {
        handle.createUpdate("delete from booking_seats where booking_id = :id").bind("id", bookingId).execute();
        handle.createUpdate("delete from standing_tickets where booking_id = :id").bind("id", bookingId).execute();
    }

    public List<CustomerBooking> listForCustomer(Handle handle, long customerId) {
        return handle.createQuery("""
                        select b.id, b.event_id, e.name as event_name, v.name as venue_name, e.starts_at,
                               b.status, b.total_minor_units, b.created_at,
                               (select count(*) from booking_seats bs where bs.booking_id = b.id) as seat_count,
                               (select count(*) from standing_tickets st where st.booking_id = b.id) as standing_count
                        from bookings b
                        join events e on e.id = b.event_id
                        join venues v on v.id = e.venue_id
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

    /** PENDING bookings old enough that their charge outcome should be settled by now. */
    public List<Long> stalePendingIds(Handle handle, long olderThanMs, int batch) {
        return handle.createQuery("""
                        select id from bookings
                        where status = 'PENDING'
                          and created_at < now() - make_interval(secs => :seconds)
                        order by created_at
                        limit :batch
                        """)
                .bind("seconds", olderThanMs / 1000.0)
                .bind("batch", batch)
                .mapTo(Long.class)
                .list();
    }

    /** Every PENDING booking is unresolved money — this count belongs on a dashboard. */
    public long countPending(Handle handle) {
        return handle.createQuery("select count(*) from bookings where status = 'PENDING'")
                .mapTo(Long.class)
                .one();
    }

    public List<Long> seatIdsOf(Handle handle, long bookingId) {
        return handle.createQuery("select seat_id from booking_seats where booking_id = :id order by seat_id")
                .bind("id", bookingId)
                .mapTo(Long.class)
                .list();
    }

    public List<StandingOrder> standingOrdersOf(Handle handle, long bookingId) {
        return handle.createQuery("""
                        select section_id, count(*) as quantity
                        from standing_tickets where booking_id = :id
                        group by section_id order by section_id
                        """)
                .bind("id", bookingId)
                .map((rs, ctx) -> new StandingOrder(rs.getLong("section_id"), rs.getInt("quantity")))
                .list();
    }

    public Optional<Booking> findById(Handle handle, long id) {
        return findById(handle, id, false);
    }

    /**
     * The reconciler's read: FOR UPDATE, because since S8 there are TWO sweepers
     * (one per replica) and both may pick up the same stale PENDING booking. The
     * loser blocks here, re-reads a status that is no longer PENDING, and walks
     * away — without the lock, both "re-checked" a stale truth and both settled
     * (the gauntlet caught the resulting double payment).
     */
    public Optional<Booking> findByIdForUpdate(Handle handle, long id) {
        return findById(handle, id, true);
    }

    private Optional<Booking> findById(Handle handle, long id, boolean forUpdate) {
        return handle.createQuery(
                        "select id, event_id, customer_id, status, total_minor_units, created_at from bookings where id = :id"
                                + (forUpdate ? " for update" : ""))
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
