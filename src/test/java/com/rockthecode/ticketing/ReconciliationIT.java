package com.rockthecode.ticketing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Reconciliation, pinned — the fix for "money moved and only the gateway knows":
 * stale PENDING bookings are settled against the gateway's own ledger. A recorded
 * successful charge completes the booking (and its idempotency key); no record
 * means no money moved — fail it and release everything.
 */
class ReconciliationIT {

    static CompositionRoot root;
    static Javalin server;
    static HttpClient http;
    static ObjectMapper json;
    static String baseUrl;

    @BeforeAll
    static void start() {
        root = CompositionRoot.create(TestDatabase.config(TestPaymentSim.baseUrl()));
        server = App.buildServer(root);
        server.start(0);
        baseUrl = "http://localhost:" + server.port();
        http = HttpClient.newHttpClient();
        json = new ObjectMapper();
    }

    @AfterAll
    static void stop() {
        server.stop();
        root.close();
    }

    @BeforeEach
    void cleanDatabase() {
        Fixtures.truncateAll(root.jdbi());
    }

    @AfterEach
    void resetPaymentSim() {
        TestPaymentSim.resetKnobs();
    }

    @Test
    void anUnheardSuccessfulChargeReconcilesToConfirmed() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);

        // gateway slower than OUR timeout (1s in test config): we hang up, it charges anyway
        TestPaymentSim.get().setLatencyMs(2_000);
        HttpResponse<String> response = book(event.eventId(), seat, token, "unheard-key-1");
        assertEquals(502, response.statusCode());

        // wait until the gateway has actually finished AND the booking is stale
        // enough for the reconciler (reconcile-after = 1s in test config)
        Thread.sleep(2_300);
        root.sweeper().runOnce();

        root.jdbi().useHandle(h -> {
            assertEquals("CONFIRMED", h.createQuery("select status from bookings order by id desc limit 1")
                    .mapTo(String.class).one(), "the gateway's ledger says the money moved");
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                    .mapTo(Long.class).one(), "the missing payment row is backfilled");
        });

        // and the customer's retry now REPLAYS the reconciled outcome
        HttpResponse<String> retry = book(event.eventId(), seat, token, "unheard-key-1");
        assertEquals(201, retry.statusCode());
        assertEquals("true", retry.headers().firstValue("Idempotency-Replayed").orElse(null));
    }

    @Test
    void aPendingBookingTheGatewayNeverSawReconcilesToFailedAndReleases() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long customerId = Fixtures.customer(root.jdbi(), "ada@test.com");
        long seat = event.seatIds().get(0);

        // forge the crash: claim committed (seat SOLD, booking PENDING), process died
        // before the charge ever left — the gateway has no record
        root.jdbi().useHandle(h -> {
            long bookingId = h.createQuery("""
                            insert into bookings (event_id, customer_id, status, total_minor_units,
                                                  created_at)
                            values (:e, :c, 'PENDING', 2500, now() - interval '1 minute')
                            returning id
                            """)
                    .bind("e", event.eventId()).bind("c", customerId)
                    .mapTo(Long.class).one();
            h.execute("update seats set status = 'SOLD' where id = " + seat);
            h.execute("insert into booking_seats (booking_id, seat_id, price_minor_units) values ("
                    + bookingId + ", " + seat + ", 2500)");
        });

        root.sweeper().runOnce();

        root.jdbi().useHandle(h -> {
            assertEquals("FAILED", h.createQuery("select status from bookings order by id desc limit 1")
                    .mapTo(String.class).one(), "no record at the gateway = no money moved");
            assertEquals("AVAILABLE", h.createQuery("select status from seats where id = :id")
                    .bind("id", seat).mapTo(String.class).one(), "the leaked seat is back on sale");
            assertEquals(0, h.createQuery("select count(*) from booking_seats").mapTo(Long.class).one());
        });
    }

    @Test
    void aHoldConfirmInterruptedMidChargeIsCompletedByTheReconciler() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("grace@test.com");
        long seat = event.seatIds().get(0);

        HttpResponse<String> held = post("/v1/events/" + event.eventId() + "/holds",
                "{\"seatIds\": [%d]}".formatted(seat), token);
        long holdId = json.readTree(held.body()).get("holdId").asLong();

        TestPaymentSim.get().setLatencyMs(2_000);
        assertEquals(502, post("/v1/holds/" + holdId + "/confirm", "", token).statusCode());

        Thread.sleep(2_300);
        root.sweeper().runOnce();

        root.jdbi().useHandle(h -> {
            assertEquals("CONFIRMED", h.createQuery("select status from holds where id = :id")
                    .bind("id", holdId).mapTo(String.class).one(),
                    "the reconciler finished the confirm the request path started");
            assertEquals("SOLD", h.createQuery("select status from seats where id = :id")
                    .bind("id", seat).mapTo(String.class).one());
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                    .mapTo(Long.class).one());
        });
    }

    @Test
    void twoReconcilersRacingTheSameBookingSettleItExactlyOnce() throws Exception {
        // since S8 every replica runs a sweeper — two reconcilers WILL pick up the
        // same stale PENDING booking. The row lock makes the loser re-read the
        // outcome instead of the stale scan; V12's unique index makes a second
        // SUCCEEDED payment impossible outright. (Found by the gauntlet: without
        // the lock, one booking collected two payments.)
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        TestPaymentSim.get().setLatencyMs(2_000);
        assertEquals(502, book(event.eventId(), event.seatIds().get(0), token, "race-key-1").statusCode());
        Thread.sleep(2_300); // gateway finishes; booking is stale enough to reconcile

        // "the twin replica": a second full app instance sharing the database
        CompositionRoot twin = CompositionRoot.create(TestDatabase.config(TestPaymentSim.baseUrl()));
        try {
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            Runnable sweepA = () -> { await(barrier); root.sweeper().runOnce(); };
            Runnable sweepB = () -> { await(barrier); twin.sweeper().runOnce(); };
            var a = new Thread(sweepA); var b = new Thread(sweepB);
            a.start(); b.start(); a.join(); b.join();
        } finally {
            twin.close();
        }

        root.jdbi().useHandle(h -> {
            assertEquals("CONFIRMED", h.createQuery("select status from bookings order by id desc limit 1")
                    .mapTo(String.class).one());
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                    .mapTo(Long.class).one(), "two reconcilers, ONE payment — the race is dead");
        });
    }

    private static void await(java.util.concurrent.CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // --- helpers -------------------------------------------------------------

    private String loginAs(String email) {
        long customerId = Fixtures.customer(root.jdbi(), email);
        return root.sessionStore().create(customerId);
    }

    private HttpResponse<String> book(long eventId, long seatId, String token, String key) throws Exception {
        return http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/v1/events/" + eventId + "/bookings"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString("{\"seatIds\": [" + seatId + "]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
