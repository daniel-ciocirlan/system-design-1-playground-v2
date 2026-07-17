package com.rockthecode.ticketing;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The observable surface, pinned end to end: requests land in RED series under
 * their route PATTERN (never a raw path), the pool reports itself, and the
 * queue-depth gauges are refreshed by the second clock — /metrics itself only
 * reads memory.
 */
class MetricsIT {

    static CompositionRoot root;
    static Javalin server;
    static HttpClient http;
    static String baseUrl;

    @BeforeAll
    static void start() {
        root = CompositionRoot.create(TestDatabase.config());
        server = App.buildServer(root);
        server.start(0);
        baseUrl = "http://localhost:" + server.port();
        http = HttpClient.newHttpClient();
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

    @Test
    void requestsLandInRedSeriesUnderTheirRoutePattern() throws Exception {
        Fixtures.smallEvent(root.jdbi(), 2, 2500);
        assertEquals(200, get("/v1/events").statusCode());
        assertEquals(404, get("/v1/events/999888777").statusCode());

        String metrics = get("/metrics").body();
        assertTrue(counterValue(metrics, "http_requests_total",
                "method=\"GET\",route=\"/v1/events\",status=\"200\"") >= 1, metrics);
        // the detail route reports under its PATTERN — one series per route, not per id
        assertTrue(counterValue(metrics, "http_requests_total",
                "method=\"GET\",route=\"/v1/events/{id}\",status=\"404\"") >= 1, metrics);
        assertFalse(metrics.contains("999888777"), "raw ids must never become label values");
        // and every request left an observation in the duration histogram
        assertTrue(metrics.contains(
                "http_request_duration_ms_count{method=\"GET\",route=\"/v1/events\"}"), metrics);
    }

    @Test
    void unknownPathsShareOneSeriesInsteadOfExplodingCardinality() throws Exception {
        assertEquals(404, get("/nope/" + System.nanoTime()).statusCode());
        String metrics = get("/metrics").body();
        assertTrue(counterValue(metrics, "http_requests_total",
                "method=\"GET\",route=\"unmatched\",status=\"404\"") >= 1, metrics);
        assertFalse(metrics.contains("/nope/"), "scanner-shaped paths must not mint new series");
    }

    @Test
    void thePoolReportsItself() throws Exception {
        String metrics = get("/metrics").body();
        assertTrue(metrics.contains("db_pool_connections{state=\"active\"}"), metrics);
        assertTrue(metrics.contains("db_pool_connections{state=\"idle\"}"), metrics);
        assertTrue(metrics.contains("db_pool_waiting_threads"), metrics);
        assertTrue(metrics.contains("# TYPE db_pool_connections gauge"), metrics);
    }

    @Test
    void queueDepthsAreRefreshedByTheSweepersClockNotTheScrape() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 2, 2500);
        long partnerId = Fixtures.partner(root.jdbi(), "GaugeHub", "tk_test_gaugehub_0123456789", "ACTIVE");
        root.jdbi().useHandle(h -> {
            long webhookId = h.createQuery("""
                            insert into partner_webhooks (partner_id, url, secret)
                            values (:p, 'http://localhost:1/webhooks', 's')
                            returning id
                            """)
                    .bind("p", partnerId).mapTo(Long.class).one();
            h.createUpdate("""
                            insert into outbox (event_type, payload, webhook_id)
                            values ('booking.created', '{}', :w)
                            """)
                    .bind("w", webhookId).execute();
            long customerId = Fixtures.customer(root.jdbi(), "gauges@test.com");
            h.createUpdate("""
                            insert into holds (event_id, customer_id, status, expires_at)
                            values (:e, :c, 'ACTIVE', now() + interval '5 minutes')
                            """)
                    .bind("e", event.eventId()).bind("c", customerId).execute();
        });

        // the rows are durable, but the gauges don't know yet — the scrape reads memory
        String before = get("/metrics").body();
        assertEquals(0, gaugeValue(before, "outbox_pending"), before);

        root.sweeper().runOnce(); // the second clock reports on its own world

        String after = get("/metrics").body();
        assertEquals(1, gaugeValue(after, "outbox_pending"), after);
        assertEquals(1, gaugeValue(after, "holds_active"), after);
        assertEquals(0, gaugeValue(after, "worker_last_run_age_seconds{worker=\"sweeper\"}"), after);
    }

    // --- helpers -------------------------------------------------------------

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static long counterValue(String metrics, String name, String labels) {
        // label order in the exposition is sorted by label name; callers pass it sorted
        Matcher matcher = Pattern.compile(Pattern.quote(name + "{" + labels + "}") + " (\\d+)")
                .matcher(metrics);
        return matcher.find() ? Long.parseLong(matcher.group(1)) : -1;
    }

    private static long gaugeValue(String metrics, String series) {
        Matcher matcher = Pattern.compile("^" + Pattern.quote(series) + " (-?\\d+)$", Pattern.MULTILINE)
                .matcher(metrics);
        return matcher.find() ? Long.parseLong(matcher.group(1)) : Long.MIN_VALUE;
    }
}
