package com.rockthecode.ticketing;

import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import com.rockthecode.ticketing.config.AppConfig;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.OrganizerRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.EventService;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The S11 extraction mechanism, pinned against TWO real databases: an event
 * whose organizer has a tenant.route.* row is served — reads, bookings, holds,
 * sweeps — from the tenant's own database, while identity stays shared and
 * cross-plane questions scatter-gather.
 *
 * The tenant database mirrors the migration's end state: full schema (the
 * shared Flyway train ran at boot), tenant data present, customer FKs dropped
 * (soft references — a foreign key cannot cross a database), and the event's
 * DIRECTORY row present on the shared plane so attribution and routing can
 * resolve it without touching the tenant.
 */
class TenantRoutingIT {

    static PostgreSQLContainer<?> tenantPg;
    static CompositionRoot root;
    static Jdbi sharedJdbi;
    static Jdbi tenantJdbi;
    static EventService events;
    static BookingService bookings;
    static long tenantOrgId;

    @BeforeAll
    static void start() {
        PostgreSQLContainer<?> shared = TestDatabase.get();
        tenantPg = new PostgreSQLContainer<>("postgres:16");
        tenantPg.start();

        // the routing table is keyed by organizer id, which must exist before the
        // config is built — the same ordering the real migration script lives with
        Flyway.configure().dataSource(shared.getJdbcUrl(), shared.getUsername(), shared.getPassword())
                .load().migrate();
        Jdbi bootstrap = Jdbi.create(shared.getJdbcUrl(), shared.getUsername(), shared.getPassword());
        Fixtures.truncateAll(bootstrap);
        tenantOrgId = bootstrap.withHandle(h -> h.createQuery(
                        "insert into organizers (name) values ('EXTRACTED-IT') returning id")
                .mapTo(Long.class).one());

        AppConfig config = new AppConfig(shared.getJdbcUrl(), shared.getUsername(), shared.getPassword(),
                4, 5_000, 1_000, null, 10, "primary", null, 30,
                Map.of(tenantOrgId, tenantPg.getJdbcUrl()), 250,
                0, "INFO", TestPaymentSim.baseUrl(), 1_000, "READ_COMMITTED",
                300, 60_000, 100, 1_000, 60_000, 50, 3);
        root = CompositionRoot.create(config); // boots + flyway-migrates the tenant DB too
        sharedJdbi = root.jdbi();
        tenantJdbi = root.tenantDatasources().extracted().get(0);

        // the migration's soft-reference step, mirrored
        tenantJdbi.useHandle(h -> h.createScript("""
                alter table bookings drop constraint bookings_customer_id_fkey;
                alter table holds drop constraint holds_customer_id_fkey;
                """).execute());

        events = new EventService(root.readRouter(), root.cacheClient(), root.objectMapper(),
                root.tenantDatasources(), new EventRepository(), new SeatRepository(),
                new SectionRepository(), new OrganizerRepository());
        bookings = new BookingService(root.jdbi(), root.readRouter(), root.cacheClient(),
                root.tenantDatasources(), new EventRepository(), new SeatRepository(),
                new SectionRepository(), new com.rockthecode.ticketing.repository.BookingRepository(),
                new com.rockthecode.ticketing.repository.PaymentRepository(),
                new com.rockthecode.ticketing.repository.HoldRepository(),
                new com.rockthecode.ticketing.repository.OutboxRepository(),
                new com.rockthecode.ticketing.payment.PaymentGateway(
                        TestPaymentSim.baseUrl(), 1_000, root.objectMapper()),
                org.jdbi.v3.core.transaction.TransactionIsolationLevel.READ_COMMITTED,
                new com.rockthecode.ticketing.idempotency.DbIdempotencyStore(),
                root.objectMapper(), 2_000);
    }

    @AfterAll
    static void stop() {
        root.close();
        tenantPg.stop();
    }

    /** An extracted event: full data in the tenant DB + a directory row on the shared plane. */
    private static Fixtures.SeededEvent extractedEvent(int seatCount) {
        Fixtures.SeededEvent seeded = Fixtures.smallEvent(tenantJdbi, seatCount, 2500);
        // pin the tenant-side event to the extracted organizer, then publish its
        // metadata to the shared directory (what the migration leaves behind)
        tenantJdbi.useHandle(h -> h.createUpdate("update events set organizer_id = :org where id = :id")
                .bind("org", tenantOrgId).bind("id", seeded.eventId()).execute());
        sharedJdbi.useHandle(h -> {
            Long venue = h.createQuery("select id from venues order by id limit 1")
                    .mapTo(Long.class).findOne().orElseGet(() -> h.createQuery(
                                    "insert into venues (name, city) values ('Directory Hall', 'Sharedville') returning id")
                            .mapTo(Long.class).one());
            h.createUpdate("""
                            insert into events (id, organizer_id, venue_id, name, starts_at, status)
                            overriding system value
                            values (:id, :org, :venue, 'Extracted Event (directory row)', now() + interval '30 days', 'ON_SALE')
                            """)
                    .bind("id", seeded.eventId()).bind("org", tenantOrgId).bind("venue", venue)
                    .execute();
        });
        return seeded;
    }

    @Test
    void anExtractedEventIsServedFromItsOwnDatabase() {
        var seeded = extractedEvent(3);
        // the truth about this seat exists ONLY in the tenant database
        tenantJdbi.useHandle(h -> h.createUpdate("update seats set status = 'SOLD' where id = :id")
                .bind("id", seeded.seatIds().get(0)).execute());
        var availability = events.getAvailability(seeded.eventId(), null);
        assertEquals(seeded.seatIds().size() - 1, availability.availableCapacity(),
                "availability must be answered by the tenant plane, not the directory");
    }

    @Test
    void aBookingOnAnExtractedEventLandsInTheTenantDatabaseOnly() {
        var seeded = extractedEvent(4);
        long customerId = Fixtures.customer(sharedJdbi, "tenant-routing@test.com"); // identity: shared plane
        long seat = seeded.seatIds().get(1);

        var confirmation = bookings.book(customerId, seeded.eventId(), List.of(seat), List.of());

        long inTenant = tenantJdbi.withHandle(h -> h.createQuery(
                        "select count(*) from bookings where id = :id")
                .bind("id", confirmation.bookingId()).mapTo(Long.class).one());
        long inShared = sharedJdbi.withHandle(h -> h.createQuery(
                        "select count(*) from bookings where id = :id")
                .bind("id", confirmation.bookingId()).mapTo(Long.class).one());
        assertEquals(1, inTenant, "the booking (and its money) lives on the tenant plane");
        assertEquals(0, inShared, "nothing about this sale may land on the shared plane");

        // and the customer's cross-plane question still has one answer:
        var mine = bookings.bookingsForCustomer(customerId, null);
        assertTrue(mine.stream().anyMatch(b -> b.bookingId() == confirmation.bookingId()),
                "my-bookings must scatter-gather across planes");
    }

    @Test
    void theSweeperSweepsEveryPlane() {
        var seeded = extractedEvent(2);
        long customerId = Fixtures.customer(sharedJdbi, "tenant-sweep@test.com");
        // an already-expired ACTIVE hold, planted directly in the tenant DB
        tenantJdbi.useHandle(h -> {
            long holdId = h.createQuery("""
                            insert into holds (event_id, customer_id, status, expires_at)
                            values (:e, :c, 'ACTIVE', now() - interval '1 minute') returning id
                            """)
                    .bind("e", seeded.eventId()).bind("c", customerId).mapTo(Long.class).one();
            h.createUpdate("insert into hold_seats (hold_id, seat_id) values (:h, :s)")
                    .bind("h", holdId).bind("s", seeded.seatIds().get(0)).execute();
            h.createUpdate("update seats set status = 'HELD' where id = :s")
                    .bind("s", seeded.seatIds().get(0)).execute();
        });

        int released = holdServiceOf().sweepExpired();

        assertTrue(released >= 1, "the second clock must tick on every data plane");
        String status = tenantJdbi.withHandle(h -> h.createQuery(
                        "select status from seats where id = :s")
                .bind("s", seeded.seatIds().get(0)).mapTo(String.class).one());
        assertEquals("AVAILABLE", status, "the tenant-plane hold released its tenant-plane seat");
    }

    private static com.rockthecode.ticketing.service.HoldService holdServiceOf() {
        return new com.rockthecode.ticketing.service.HoldService(root.jdbi(), root.cacheClient(),
                root.readRouter(), root.tenantDatasources(),
                new EventRepository(), new SeatRepository(), new SectionRepository(),
                new com.rockthecode.ticketing.repository.HoldRepository(),
                org.jdbi.v3.core.transaction.TransactionIsolationLevel.READ_COMMITTED,
                java.time.Duration.ofSeconds(300), 100);
    }
}
