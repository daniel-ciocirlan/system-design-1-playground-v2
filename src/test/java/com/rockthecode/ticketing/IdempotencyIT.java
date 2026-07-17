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
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The S4 guarantee, pinned: one Idempotency-Key = at most one executed booking
 * intent. Replays are byte-identical; concurrent duplicates converge on the one
 * execution; reused keys are a loud 422; failed attempts un-burn the key.
 */
class IdempotencyIT {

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
    void sameKeyReplaysTheExactSameBytesAndChargesOnce() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        String body = "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0));

        HttpResponse<String> first = book(event.eventId(), body, token, "replay-test-key-1");
        assertEquals(201, first.statusCode());

        HttpResponse<String> second = book(event.eventId(), body, token, "replay-test-key-1");
        assertEquals(201, second.statusCode());
        assertEquals("true", second.headers().firstValue("Idempotency-Replayed").orElse(null),
                "the replay must identify itself");
        assertEquals(first.body(), second.body(), "replay must be byte-identical");

        root.jdbi().useHandle(h -> {
            assertEquals(1, h.createQuery("select count(*) from bookings").mapTo(Long.class).one());
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                    .mapTo(Long.class).one(), "one intent, one charge");
        });
    }

    @Test
    void sixteenSimultaneousRequestsWithOneKeyExecuteExactlyOnce() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long sectionId = Fixtures.standingSection(root.jdbi(), event.eventId(), event.tierId(), 100);
        String token = loginAs("crowd@test.com");
        String body = "{\"standing\": [{\"sectionId\": %d, \"quantity\": 2}]}".formatted(sectionId);

        int threads = 16;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        Set<String> bodies = ConcurrentHashMap.newKeySet();
        AtomicInteger non201 = new AtomicInteger();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        HttpResponse<String> response = book(event.eventId(), body, token, "storm-key");
                        if (response.statusCode() == 201) {
                            bodies.add(response.body());
                        } else {
                            non201.incrementAndGet();
                        }
                    } catch (Exception e) {
                        non201.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            go.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "storm did not finish");
        }

        assertEquals(0, non201.get(), "every duplicate converges on the one result");
        assertEquals(1, bodies.size(), "all sixteen callers saw the same bytes");
        root.jdbi().useHandle(h -> {
            assertEquals(1, h.createQuery("select count(*) from bookings").mapTo(Long.class).one(),
                    "sixteen requests, ONE booking");
            assertEquals(2, h.createQuery("select count(*) from standing_tickets").mapTo(Long.class).one(),
                    "the intent's 2 tickets, not 32");
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                    .mapTo(Long.class).one(), "one charge");
        });
    }

    @Test
    void sameKeyWithADifferentRequestIsA422() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");

        assertEquals(201, book(event.eventId(),
                "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0)), token, "reuse-key").statusCode());

        HttpResponse<String> reused = book(event.eventId(),
                "{\"seatIds\": [%d]}".formatted(event.seatIds().get(1)), token, "reuse-key");
        assertEquals(422, reused.statusCode());
        assertEquals("IDEMPOTENCY_KEY_REUSE", json.readTree(reused.body()).get("code").asText());
    }

    @Test
    void aFailedClaimDoesNotBurnTheKey() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);
        assertEquals(201, book(event.eventId(), "{\"seatIds\": [%d]}".formatted(seat), token, "first-key").statusCode());

        // the same seat under a NEW key: claim fails with 409, nothing was charged...
        HttpResponse<String> conflict = book(event.eventId(), "{\"seatIds\": [%d]}".formatted(seat), token, "second-key");
        assertEquals(409, conflict.statusCode());
        root.jdbi().useHandle(h -> assertEquals(0,
                h.createQuery("select count(*) from idempotency_keys where key = 'second-key'")
                        .mapTo(Long.class).one(), "a rolled-back claim releases its key"));

        // ...so the key is free to carry a corrected intent
        assertEquals(201, book(event.eventId(),
                "{\"seatIds\": [%d]}".formatted(event.seatIds().get(1)), token, "second-key").statusCode());
    }

    @Test
    void aDeclinedPaymentUnburnsTheKeySoTheRetryIsAFreshAttempt() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("grace@test.com");
        String body = "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0));

        TestPaymentSim.get().setDeclineRate(1.0);
        assertEquals(402, book(event.eventId(), body, token, "declined-key").statusCode());
        root.jdbi().useHandle(h -> assertEquals(0,
                h.createQuery("select count(*) from idempotency_keys").mapTo(Long.class).one(),
                "declined = terminal, no money moved — the key is released"));

        // customer fixes their card; the SAME key now executes a fresh attempt
        TestPaymentSim.get().setDeclineRate(0.0);
        assertEquals(201, book(event.eventId(), body, token, "declined-key").statusCode());
        root.jdbi().useHandle(h -> assertEquals(1,
                h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                        .mapTo(Long.class).one()));
    }

    @Test
    void keylessRequestsBehaveExactlyAsBefore() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        String body = "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0));

        assertEquals(201, book(event.eventId(), body, token, null).statusCode());
        // the un-keyed retry of the same request is the OLD failure mode: 409, because
        // the seat is taken — nothing replays, nothing deduplicates
        assertEquals(409, book(event.eventId(), body, token, null).statusCode());
        root.jdbi().useHandle(h -> assertEquals(0,
                h.createQuery("select count(*) from idempotency_keys").mapTo(Long.class).one()));
    }

    @Test
    void theMemoryStoreGivesTheSameSemanticsOnOneInstance() throws Exception {
        // idempotency.store=memory — correct on a single instance, which is exactly
        // what makes it tempting. (What it costs is a later station's subject.)
        var pg = TestDatabase.get();
        var memoryConfig = new com.rockthecode.ticketing.config.AppConfig(
                pg.getJdbcUrl(), pg.getUsername(), pg.getPassword(),
                4, 5_000, 1_000, 0, "INFO", TestPaymentSim.baseUrl(), 1_000,
                "READ_COMMITTED", "memory",
                300, 60_000, 100, 1_000, 60_000, 50, 3);
        CompositionRoot memoryRoot = CompositionRoot.create(memoryConfig);
        Javalin memoryServer = App.buildServer(memoryRoot).start(0);
        try {
            var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
            long customerId = Fixtures.customer(root.jdbi(), "mem@test.com");
            String token = memoryRoot.sessionStore().create(customerId);
            String body = "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0));
            String url = "http://localhost:" + memoryServer.port();

            HttpResponse<String> first = http.send(HttpRequest.newBuilder(
                            URI.create(url + "/v1/events/" + event.eventId() + "/bookings"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .header("Idempotency-Key", "memory-key-1")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> second = http.send(HttpRequest.newBuilder(
                            URI.create(url + "/v1/events/" + event.eventId() + "/bookings"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .header("Idempotency-Key", "memory-key-1")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(201, first.statusCode());
            assertEquals(201, second.statusCode());
            assertEquals(first.body(), second.body(), "replays work — on THIS instance");
            root.jdbi().useHandle(h -> {
                assertEquals(1, h.createQuery("select count(*) from bookings").mapTo(Long.class).one());
                assertEquals(0, h.createQuery("select count(*) from idempotency_keys").mapTo(Long.class).one(),
                        "nothing durable: the map is the only record, and it dies with the process");
            });
        } finally {
            memoryServer.stop();
            memoryRoot.close();
        }
    }

    // --- helpers -------------------------------------------------------------

    private String loginAs(String email) {
        long customerId = Fixtures.customer(root.jdbi(), email);
        return root.sessionStore().create(customerId);
    }

    private HttpResponse<String> book(long eventId, String body, String token, String idempotencyKey)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/v1/events/" + eventId + "/bookings"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
