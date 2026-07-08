package com.rockthecode.ticketing;

import com.rockthecode.ticketing.auth.Passwords;
import org.jdbi.v3.core.Jdbi;

import java.util.List;

/** Small, explicit SQL fixtures. Returns the generated ids the tests need. */
public final class Fixtures {

    public static final String PASSWORD = "demo";
    // why: PBKDF2 is ~50ms per hash — compute once, reuse for every fixture customer
    private static final String PASSWORD_HASH = Passwords.hash(PASSWORD);

    public record SeededEvent(long organizerId, long eventId, long tierId, List<Long> seatIds, int tierPrice) {}

    private Fixtures() {}

    public static void truncateAll(Jdbi jdbi) {
        jdbi.useHandle(h -> h.execute(
                "truncate payments, standing_tickets, booking_seats, bookings, customers, seats, seat_rows, sections, pricing_tiers, events, organizers restart identity cascade"));
    }

    public static long customer(Jdbi jdbi, String email) {
        return jdbi.withHandle(h -> h.createQuery(
                        "insert into customers (email, full_name, password_hash) values (:email, 'Test Customer', :hash) returning id")
                .bind("email", email)
                .bind("hash", PASSWORD_HASH)
                .mapTo(Long.class)
                .one());
    }

    /** One organizer, one ON_SALE event, one tier, one section, one row, {@code seatCount} AVAILABLE seats. */
    public static SeededEvent smallEvent(Jdbi jdbi, int seatCount, int tierPriceMinorUnits) {
        return jdbi.inTransaction(h -> {
            long organizerId = h.createQuery("insert into organizers (name) values ('Test Org') returning id")
                    .mapTo(Long.class).one();
            long eventId = h.createQuery("""
                            insert into events (organizer_id, name, venue_name, starts_at, status)
                            values (:org, 'Test Event', 'Test Hall', now() + interval '30 days', 'ON_SALE')
                            returning id
                            """)
                    .bind("org", organizerId)
                    .mapTo(Long.class).one();
            long tierId = h.createQuery(
                            "insert into pricing_tiers (event_id, name, price_minor_units) values (:e, 'Standard', :p) returning id")
                    .bind("e", eventId).bind("p", tierPriceMinorUnits)
                    .mapTo(Long.class).one();
            long sectionId = h.createQuery("insert into sections (event_id, name) values (:e, 'Floor') returning id")
                    .bind("e", eventId).mapTo(Long.class).one();
            long rowId = h.createQuery("insert into seat_rows (section_id, label) values (:s, 'A') returning id")
                    .bind("s", sectionId).mapTo(Long.class).one();

            var batch = h.prepareBatch(
                    "insert into seats (row_id, event_id, pricing_tier_id, seat_number) values (:r, :e, :t, :n)");
            for (int n = 1; n <= seatCount; n++) {
                batch.bind("r", rowId).bind("e", eventId).bind("t", tierId).bind("n", n).add();
            }
            List<Long> seatIds = batch.executePreparedBatch("id").mapTo(Long.class).list();
            return new SeededEvent(organizerId, eventId, tierId, seatIds, tierPriceMinorUnits);
        });
    }

    /** A STANDING section ("Golden Circle") on an existing event, priced at the given tier. */
    public static long standingSection(Jdbi jdbi, long eventId, long tierId, int capacity) {
        return jdbi.withHandle(h -> h.createQuery("""
                        insert into sections (event_id, name, kind, standing_capacity, pricing_tier_id)
                        values (:e, 'Golden Circle', 'STANDING', :capacity, :t)
                        returning id
                        """)
                .bind("e", eventId)
                .bind("capacity", capacity)
                .bind("t", tierId)
                .mapTo(Long.class)
                .one());
    }
}
