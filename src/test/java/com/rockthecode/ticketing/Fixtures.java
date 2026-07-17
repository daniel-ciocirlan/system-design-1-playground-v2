package com.rockthecode.ticketing;

import com.rockthecode.ticketing.auth.Passwords;
import com.rockthecode.ticketing.auth.Tokens;
import com.rockthecode.ticketing.repository.PartnerRepository;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.util.List;

/** Small, explicit SQL fixtures. Returns the generated ids the tests need. */
public final class Fixtures {

    public static final String PASSWORD = "demo";
    // why: PBKDF2 is ~50ms per hash — compute once, reuse for every fixture customer
    private static final String PASSWORD_HASH = Passwords.hash(PASSWORD);

    public record SeededEvent(long organizerId, long venueId, long eventId, long tierId,
                              List<Long> venueSeatIds, List<Long> seatIds, int tierPrice) {}

    private Fixtures() {}

    public static void truncateAll(Jdbi jdbi) {
        jdbi.useHandle(h -> h.execute("""
                truncate sessions, outbox, partner_webhooks, hold_standing, hold_seats, holds,
                         idempotency_keys, partners, payments, standing_tickets, booking_seats,
                         bookings, customers, seats, sections, venue_seats, venue_rows,
                         venue_sections, venues, pricing_tiers, events, organizers
                restart identity cascade"""));
    }

    /** A partner with a service-account customer; returns the service customer id. */
    public static long partner(Jdbi jdbi, String name, String token, String status) {
        return jdbi.withHandle(h -> {
            long customerId = h.createQuery(
                            "insert into customers (email, first_name, last_name, password_hash) values (:email, :name, '(service account)', :hash) returning id")
                    .bind("email", "service+" + name.toLowerCase() + "@test.com")
                    .bind("name", name)
                    .bind("hash", PASSWORD_HASH)
                    .mapTo(Long.class).one();
            new PartnerRepository().insert(h, name, Tokens.sha256Hex(token), status, customerId);
            return customerId;
        });
    }

    public static long customer(Jdbi jdbi, String email) {
        return jdbi.withHandle(h -> h.createQuery(
                        "insert into customers (email, first_name, last_name, password_hash) values (:email, 'Test', 'Customer', :hash) returning id")
                .bind("email", email)
                .bind("hash", PASSWORD_HASH)
                .mapTo(Long.class)
                .one());
    }

    /**
     * One organizer, one venue with a one-row 'Floor' template of {@code seatCount}
     * seats, and one ON_SALE event instantiated from it (one tier, all AVAILABLE).
     */
    public static SeededEvent smallEvent(Jdbi jdbi, int seatCount, int tierPriceMinorUnits) {
        return jdbi.inTransaction(h -> {
            long organizerId = h.createQuery("insert into organizers (name) values ('Test Org') returning id")
                    .mapTo(Long.class).one();
            long venueId = h.createQuery(
                            "insert into venues (name, city) values ('Test Hall ' || (select count(*) from venues), 'Testville') returning id")
                    .mapTo(Long.class).one();
            long venueSectionId = h.createQuery(
                            "insert into venue_sections (venue_id, name, kind) values (:v, 'Floor', 'SEATED') returning id")
                    .bind("v", venueId).mapTo(Long.class).one();
            long venueRowId = h.createQuery(
                            "insert into venue_rows (venue_section_id, label) values (:s, 'A') returning id")
                    .bind("s", venueSectionId).mapTo(Long.class).one();
            var venueSeatBatch = h.prepareBatch(
                    "insert into venue_seats (venue_row_id, seat_number) values (:r, :n)");
            for (int n = 1; n <= seatCount; n++) {
                venueSeatBatch.bind("r", venueRowId).bind("n", n).add();
            }
            List<Long> venueSeatIds = venueSeatBatch.executePreparedBatch("id").mapTo(Long.class).list();

            long eventId = h.createQuery("""
                            insert into events (organizer_id, venue_id, name, starts_at, status)
                            values (:org, :venue, 'Test Event', now() + interval '30 days', 'ON_SALE')
                            returning id
                            """)
                    .bind("org", organizerId)
                    .bind("venue", venueId)
                    .mapTo(Long.class).one();
            long tierId = h.createQuery(
                            "insert into pricing_tiers (event_id, name, price_minor_units) values (:e, 'Standard', :p) returning id")
                    .bind("e", eventId).bind("p", tierPriceMinorUnits)
                    .mapTo(Long.class).one();

            List<Long> seatIds = instantiate(h, eventId, venueSectionId, venueSeatIds, tierId);
            return new SeededEvent(organizerId, venueId, eventId, tierId, venueSeatIds, seatIds, tierPriceMinorUnits);
        });
    }

    /** A second event at the SAME venue, instantiated from the same template. */
    public static SeededEvent secondEventAtVenue(Jdbi jdbi, SeededEvent first) {
        return jdbi.inTransaction(h -> {
            long venueSectionId = h.createQuery(
                            "select id from venue_sections where venue_id = :v and kind = 'SEATED' order by id limit 1")
                    .bind("v", first.venueId()).mapTo(Long.class).one();
            long eventId = h.createQuery("""
                            insert into events (organizer_id, venue_id, name, starts_at, status)
                            values (:org, :venue, 'Second Test Event', now() + interval '60 days', 'ON_SALE')
                            returning id
                            """)
                    .bind("org", first.organizerId())
                    .bind("venue", first.venueId())
                    .mapTo(Long.class).one();
            long tierId = h.createQuery(
                            "insert into pricing_tiers (event_id, name, price_minor_units) values (:e, 'Standard', :p) returning id")
                    .bind("e", eventId).bind("p", first.tierPrice())
                    .mapTo(Long.class).one();

            List<Long> seatIds = instantiate(h, eventId, venueSectionId, first.venueSeatIds(), tierId);
            return new SeededEvent(first.organizerId(), first.venueId(), eventId, tierId,
                    first.venueSeatIds(), seatIds, first.tierPrice());
        });
    }

    private static List<Long> instantiate(Handle h, long eventId, long venueSectionId,
                                          List<Long> venueSeatIds, long tierId) {
        h.createUpdate("insert into sections (event_id, venue_section_id) values (:e, :vs)")
                .bind("e", eventId).bind("vs", venueSectionId).execute();
        var batch = h.prepareBatch(
                "insert into seats (event_id, venue_seat_id, pricing_tier_id) values (:e, :vseat, :t)");
        for (long venueSeatId : venueSeatIds) {
            batch.bind("e", eventId).bind("vseat", venueSeatId).bind("t", tierId).add();
        }
        return batch.executePreparedBatch("id").mapTo(Long.class).list();
    }

    /** A STANDING area ("Golden Circle") added to the event's venue + configured for this event. */
    public static long standingSection(Jdbi jdbi, long eventId, long tierId, int capacity) {
        return jdbi.inTransaction(h -> {
            long venueId = h.createQuery("select venue_id from events where id = :e")
                    .bind("e", eventId).mapTo(Long.class).one();
            long venueSectionId = h.createQuery(
                            "insert into venue_sections (venue_id, name, kind) values (:v, 'Golden Circle', 'STANDING') returning id")
                    .bind("v", venueId).mapTo(Long.class).one();
            return h.createQuery("""
                            insert into sections (event_id, venue_section_id, standing_capacity, pricing_tier_id)
                            values (:e, :vs, :capacity, :t)
                            returning id
                            """)
                    .bind("e", eventId)
                    .bind("vs", venueSectionId)
                    .bind("capacity", capacity)
                    .bind("t", tierId)
                    .mapTo(Long.class)
                    .one();
        });
    }
}
