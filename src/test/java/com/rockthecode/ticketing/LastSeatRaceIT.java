package com.rockthecode.ticketing;

import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import com.rockthecode.ticketing.config.AppConfig;
import com.rockthecode.ticketing.idempotency.DbIdempotencyStore;
import com.rockthecode.ticketing.domain.StandingOrder;
import com.rockthecode.ticketing.payment.PaymentGateway;
import com.rockthecode.ticketing.repository.BookingRepository;
import com.rockthecode.ticketing.repository.HoldRepository;
import com.rockthecode.ticketing.repository.OutboxRepository;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.PaymentRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import com.rockthecode.ticketing.service.BookingService;
import com.rockthecode.ticketing.service.ConflictException;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The S2 guarantee, pinned: under a truly simultaneous crowd (barrier-released
 * threads), a seat sells EXACTLY once and a standing section never exceeds capacity
 * — at READ_COMMITTED, with the losers receiving clean retryable conflicts and no
 * money moving for them.
 */
class LastSeatRaceIT {

    private static final int THREADS = 32;

    static CompositionRoot root;
    static BookingService bookings;

    @BeforeAll
    static void start() {
        // why: a dedicated root with a 16-connection pool — the default test pool of 4
        // would serialize the crowd through the pool and mask the very race under test
        PostgreSQLContainer<?> pg = TestDatabase.get();
        AppConfig config = new AppConfig(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword(),
                16, 5_000, 1_000, null, 10, "primary", null, 30, java.util.Map.of(), 250,
                0, "INFO", TestPaymentSim.baseUrl(), 1_000, "READ_COMMITTED",
                300, 60_000, 100, 1_000, 60_000, 50, 3);
        root = CompositionRoot.create(config);
        bookings = new BookingService(root.jdbi(), root.readRouter(), root.cacheClient(),
                root.tenantDatasources(), new EventRepository(), new SeatRepository(),
                new SectionRepository(), new BookingRepository(), new PaymentRepository(),
                new HoldRepository(), new OutboxRepository(),
                new PaymentGateway(TestPaymentSim.baseUrl(), 1_000, root.objectMapper()),
                TransactionIsolationLevel.READ_COMMITTED,
                new DbIdempotencyStore(), root.objectMapper(), 2_000);
    }

    @AfterAll
    static void stop() {
        root.close();
    }

    @BeforeEach
    void cleanDatabase() {
        Fixtures.truncateAll(root.jdbi());
        TestPaymentSim.resetKnobs();
    }

    @Test
    void aSeatSellsExactlyOnceUnderASimultaneousCrowd() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 5, 2500);
        long customerId = Fixtures.customer(root.jdbi(), "crowd@test.com");
        long seat = event.seatIds().get(0);

        int successes = crowd(() ->
                bookings.book(customerId, event.eventId(), List.of(seat), List.of()));

        assertEquals(1, successes, "one chair, one sale");
        root.jdbi().useHandle(h -> {
            assertEquals(1, h.createQuery("select count(*) from booking_seats where seat_id = :s")
                    .bind("s", seat).mapTo(Long.class).one());
            assertEquals(1, h.createQuery("select count(*) from bookings where status = 'CONFIRMED'")
                    .mapTo(Long.class).one());
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                    .mapTo(Long.class).one(), "losers were rejected before any charge");
        });
    }

    @Test
    void aStandingSectionNeverExceedsCapacityUnderASimultaneousCrowd() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long sectionId = Fixtures.standingSection(root.jdbi(), event.eventId(), event.tierId(), 3);
        long customerId = Fixtures.customer(root.jdbi(), "crowd@test.com");

        int successes = crowd(() ->
                bookings.book(customerId, event.eventId(), List.of(),
                        List.of(new StandingOrder(sectionId, 1))));

        assertEquals(3, successes, "capacity 3 admits exactly 3");
        root.jdbi().useHandle(h -> {
            assertEquals(3, h.createQuery("select count(*) from standing_tickets where section_id = :s")
                    .bind("s", sectionId).mapTo(Long.class).one());
        });
    }

    /** Releases {@code THREADS} runnables through a barrier at once; counts successes. */
    private int crowd(Runnable booking) throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger unexpected = new AtomicInteger();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < THREADS; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        booking.run();
                        successes.incrementAndGet();
                    } catch (ConflictException expected) {
                        // SEAT_ALREADY_SOLD, STANDING_SOLD_OUT, or BOOKING_CONFLICT — all fine
                    } catch (Exception e) {
                        unexpected.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            go.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "crowd did not finish in time");
        }
        assertEquals(0, unexpected.get(), "losers must fail with clean conflicts, not errors");
        return successes.get();
    }
}
