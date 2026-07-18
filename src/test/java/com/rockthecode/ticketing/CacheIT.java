package com.rockthecode.ticketing;

import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import com.rockthecode.ticketing.cache.CacheClient;
import com.rockthecode.ticketing.config.AppConfig;
import com.rockthecode.ticketing.metrics.Metrics;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.OrganizerRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.EventService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The S10 cache contract, pinned against a REAL Redis:
 *  - a hit serves the stored response without a database load;
 *  - every availability-changing write invalidates — a sale is visible to the
 *    very next read, not TTL-later;
 *  - a crowd of simultaneous misses collapses to ONE load (single-flight);
 *  - a token-carrying read never consults the cache (RYW outranks it);
 *  - a dead Redis degrades into a slower system, never a failing one.
 */
class CacheIT {

    static GenericContainer<?> redis;
    static CompositionRoot root;
    static EventService events;
    static BookingService bookings;

    @BeforeAll
    static void start() {
        redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
        redis.start();
        PostgreSQLContainer<?> pg = TestDatabase.get();
        AppConfig config = new AppConfig(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword(),
                4, 5_000, 1_000, null, 10, "primary",
                "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379), 30,
                java.util.Map.of(), 250,
                0, "INFO", TestPaymentSim.baseUrl(), 1_000, "READ_COMMITTED",
                300, 60_000, 100, 1_000, 60_000, 50, 3);
        root = CompositionRoot.create(config);
        events = new EventService(root.readRouter(), root.cacheClient(), root.objectMapper(),
                root.tenantDatasources(), new EventRepository(), new SeatRepository(),
                new SectionRepository(), new OrganizerRepository());
        bookings = bookingService();
    }

    private static BookingService bookingService() {
        return new BookingService(root.jdbi(), root.readRouter(), root.cacheClient(),
                root.tenantDatasources(), new EventRepository(), new SeatRepository(), new SectionRepository(),
                new com.rockthecode.ticketing.repository.BookingRepository(),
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
        redis.stop();
    }

    @BeforeEach
    void clean() throws Exception {
        Fixtures.truncateAll(root.jdbi());
        TestPaymentSim.resetKnobs();
        redis.execInContainer("redis-cli", "flushall");
    }

    @Test
    void aHitServesTheStoredResponseWithoutAnotherDatabaseLoad() {
        var seeded = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long fills0 = counter("cache_fills_total");
        long hits0 = counter("cache_requests_total{result=\"hit\"}");
        String first = events.getAvailabilityJson(seeded.eventId(), null);
        String second = events.getAvailabilityJson(seeded.eventId(), null);
        assertEquals(first, second, "a hit is the stored bytes, verbatim");
        assertEquals(fills0 + 1, counter("cache_fills_total"), "one miss, one load — then hits");
        assertEquals(hits0 + 1, counter("cache_requests_total{result=\"hit\"}"));
    }

    @Test
    void aBookingIsVisibleToTheVeryNextRead() {
        var seeded = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long customerId = Fixtures.customer(root.jdbi(), "cache@test.com");
        long seat = seeded.seatIds().get(0);
        events.getAvailabilityJson(seeded.eventId(), null); // warm with the pre-sale map

        bookings.book(customerId, seeded.eventId(), List.of(seat), List.of());

        // no token, no TTL wait: post-commit invalidation makes the next public
        // read load fresh truth — the S10 contract in one assertion
        assertEquals("SOLD", seatStatus(events.getAvailabilityJson(seeded.eventId(), null), seat),
                "the just-sold seat must not be offered to the next reader");
        assertTrue(root.metrics().render().contains("cache_invalidations_total"),
                "the sale must have invalidated, not waited for TTL");
    }

    @Test
    void simultaneousMissesCollapseToOneLoad() throws Exception {
        // straight at the CacheClient: 16 threads, one cold key, a slow loader
        CacheClient cache = root.cacheClient();
        AtomicInteger loads = new AtomicInteger();
        int crowd = 16;
        CountDownLatch ready = new CountDownLatch(crowd);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(crowd);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < crowd; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        cache.readThrough("singleflight-test", floor -> {
                            loads.incrementAndGet();
                            sleep(150); // wide enough that every thread arrives mid-fill
                            return "the answer";
                        });
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            go.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS));
        }
        assertEquals(1, loads.get(), "one leader loads; fifteen wait for its fill");
        assertEquals(15, counter("cache_singleflight_waits_total"),
                "every non-leader waited instead of loading");
    }

    @Test
    void aTokenCarryingReadNeverConsultsTheCache() {
        var seeded = Fixtures.smallEvent(root.jdbi(), 2, 2500);
        events.getAvailabilityJson(seeded.eventId(), null); // warm
        // poison check: sell a seat OUTSIDE the service layer (no invalidation),
        // then read with a token — the answer must be current anyway
        long seat = seeded.seatIds().get(0);
        root.jdbi().useHandle(h -> h.createUpdate("update seats set status = 'SOLD' where id = :id")
                .bind("id", seat).execute());
        String freshRead = events.getAvailabilityJson(seeded.eventId(), "0/0");
        assertEquals("SOLD", seatStatus(freshRead, seat),
                "a freshness claim must bypass the stored (now wrong) entry");
    }

    @Test
    void aDeadRedisDegradesIntoMissesNotFailures() {
        Metrics metrics = new Metrics();
        // port 1: nothing listens there — every operation fails fast
        try (CacheClient dead = new CacheClient("redis://localhost:1", 30, metrics)) {
            String result = dead.readThrough("any-key", floor -> "loaded anyway");
            assertEquals("loaded anyway", result, "a broken cache is a slow system, not a down one");
        }
        assertTrue(metrics.render().contains("cache_errors_total"),
                "the degradation must be visible, not silent");
    }

    /** Current value of a counter series in this root's metrics (0 if unseen). */
    private static long counter(String series) {
        return root.metrics().render().lines()
                .filter(line -> line.startsWith(series + " "))
                .mapToLong(line -> Long.parseLong(line.substring(line.lastIndexOf(' ') + 1)))
                .findFirst().orElse(0);
    }

    private static String seatStatus(String availabilityJson, long seatId) {
        try {
            var availability = root.objectMapper().readValue(availabilityJson,
                    com.rockthecode.ticketing.domain.EventAvailability.class);
            return availability.sections().stream()
                    .flatMap(section -> section.rows().stream())
                    .flatMap(row -> row.seats().stream())
                    .filter(seat -> seat.id() == seatId)
                    .findFirst().orElseThrow()
                    .status().name();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
