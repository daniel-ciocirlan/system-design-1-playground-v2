package com.rockthecode.ticketing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.auth.Tokens;
import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The transactional outbox, pinned: the announcement commits WITH the booking;
 * delivery is signed, retried with backoff, survives receiver failures, and gives
 * up loudly (DEAD) past the attempt budget.
 */
class OutboxIT {

    static final String SECRET = "whsec_test_secret_0123456789";

    static CompositionRoot root;
    static Javalin server;
    static Javalin sink;
    static HttpClient http;
    static ObjectMapper json;
    static String baseUrl;

    // the receiving partner, controllable per test
    static final List<ReceivedWebhook> received = new CopyOnWriteArrayList<>();
    static final AtomicInteger failNext = new AtomicInteger(0);

    record ReceivedWebhook(String event, String delivery, String signature, String correlationId, String body) {}

    @BeforeAll
    static void start() {
        root = CompositionRoot.create(TestDatabase.config(TestPaymentSim.baseUrl()));
        server = App.buildServer(root);
        server.start(0);
        baseUrl = "http://localhost:" + server.port();
        http = HttpClient.newHttpClient();
        json = new ObjectMapper();

        sink = Javalin.create().post("/webhooks", ctx -> {
            if (failNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                ctx.status(500);
                return;
            }
            received.add(new ReceivedWebhook(
                    ctx.header("X-Webhook-Event"),
                    ctx.header("X-Webhook-Delivery"),
                    ctx.header("X-Webhook-Signature"),
                    ctx.header("X-Correlation-Id"),
                    ctx.body()));
            ctx.status(200);
        }).start(0);
    }

    @AfterAll
    static void stop() {
        sink.stop();
        server.stop();
        root.close();
    }

    @BeforeEach
    void reset() {
        Fixtures.truncateAll(root.jdbi());
        received.clear();
        failNext.set(0);
        TestPaymentSim.resetKnobs();
    }

    @Test
    void theAnnouncementCommitsWithTheBooking() throws Exception {
        registerWebhook();
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        bookSeat(event.eventId(), event.seatIds().get(0));

        // no worker has run — the outbox row is already durable, born in the settle txn
        root.jdbi().useHandle(h -> {
            assertEquals(1, h.createQuery(
                            "select count(*) from outbox where status = 'PENDING' and event_type = 'booking.created'")
                    .mapTo(Long.class).one());
        });
        assertEquals(0, received.size(), "nothing delivered yet — the fact and its announcement are decoupled");
    }

    @Test
    void deliveryIsSignedAndVerifiable() throws Exception {
        registerWebhook();
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        bookSeat(event.eventId(), event.seatIds().get(0));

        assertEquals(1, root.outboxWorker().runOnce());
        assertEquals(1, received.size());
        ReceivedWebhook webhook = received.get(0);
        assertEquals("booking.created", webhook.event());
        assertEquals("sha256=" + Tokens.hmacSha256Hex(SECRET, webhook.body()), webhook.signature(),
                "the receiver can verify sender + integrity with the shared secret");
        JsonNode payload = json.readTree(webhook.body());
        assertEquals("booking.created", payload.get("type").asText());
        assertTrue(payload.get("bookingId").asLong() > 0);

        root.jdbi().useHandle(h -> assertEquals("DELIVERED",
                h.createQuery("select status from outbox order by id desc limit 1").mapTo(String.class).one()));
    }

    @Test
    void aFailingReceiverGetsRetriesWithBackoffThenSucceeds() throws Exception {
        registerWebhook();
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        bookSeat(event.eventId(), event.seatIds().get(0));

        failNext.set(2); // the partner has a bad moment
        assertEquals(0, root.outboxWorker().runOnce(), "attempt 1 fails");
        Thread.sleep(120); // test retry base is 50ms — the row comes due again
        assertEquals(0, root.outboxWorker().runOnce(), "attempt 2 fails");
        Thread.sleep(220);
        assertEquals(1, root.outboxWorker().runOnce(), "attempt 3 lands");

        assertEquals(1, received.size(), "delivered exactly once to the recovered receiver");
        root.jdbi().useHandle(h -> {
            assertEquals("DELIVERED", h.createQuery("select status from outbox order by id desc limit 1")
                    .mapTo(String.class).one());
            assertEquals(3, h.createQuery("select attempts from outbox order by id desc limit 1")
                    .mapTo(Integer.class).one());
        });
    }

    @Test
    void aDeadReceiverEventuallyGoesDeadNotForever() throws Exception {
        registerWebhook();
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        bookSeat(event.eventId(), event.seatIds().get(0));

        failNext.set(100); // the partner is gone
        for (int i = 0; i < 3; i++) {          // test budget: max-attempts = 3
            root.outboxWorker().runOnce();
            Thread.sleep(250);
        }
        root.jdbi().useHandle(h -> assertEquals("DEAD",
                h.createQuery("select status from outbox order by id desc limit 1").mapTo(String.class).one(),
                "past the budget the row is parked, visible in SQL — not retried forever"));
    }

    @Test
    void theRequestsCorrelationIdCrossesTheAsyncBoundary() throws Exception {
        registerWebhook();
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long customerId = Fixtures.customer(root.jdbi(), "outbox@test.com");
        String token = root.sessionStore().create(customerId);

        // the caller stitches its own trace id into the request...
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/v1/events/" + event.eventId() + "/bookings"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .header("X-Correlation-Id", "trace-me-42")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"seatIds\": [" + event.seatIds().get(0) + "]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, response.statusCode());

        // ...the outbox row born in the settle transaction remembers it...
        root.jdbi().useHandle(h -> assertEquals("trace-me-42",
                h.createQuery("select correlation_id from outbox order by id desc limit 1")
                        .mapTo(String.class).one()));

        // ...and the delivery, on a different thread on a different clock, still carries it
        assertEquals(1, root.outboxWorker().runOnce());
        assertEquals("trace-me-42", received.get(0).correlationId(),
                "one id follows request -> txn -> outbox -> worker -> partner");
    }

    @Test
    void aBookingWithNoRegisteredWebhooksWritesNothing() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        bookSeat(event.eventId(), event.seatIds().get(0));
        root.jdbi().useHandle(h -> assertEquals(0,
                h.createQuery("select count(*) from outbox").mapTo(Long.class).one()));
    }

    // --- helpers -------------------------------------------------------------

    private void registerWebhook() {
        Fixtures.partner(root.jdbi(), "SinkHub", "tk_test_sinkhub_0123456789", "ACTIVE");
        root.jdbi().useHandle(h -> {
            long partnerId = h.createQuery("select id from partners where name = 'SinkHub'")
                    .mapTo(Long.class).one();
            h.createUpdate("insert into partner_webhooks (partner_id, url, secret) values (:p, :u, :s)")
                    .bind("p", partnerId)
                    .bind("u", "http://localhost:" + sink.port() + "/webhooks")
                    .bind("s", SECRET)
                    .execute();
        });
    }

    private void bookSeat(long eventId, long seatId) throws Exception {
        long customerId = Fixtures.customer(root.jdbi(), "outbox@test.com");
        String token = root.sessionStore().create(customerId);
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/v1/events/" + eventId + "/bookings"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString("{\"seatIds\": [" + seatId + "]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, response.statusCode());
    }
}
