package com.rockthecode.ticketing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The S3 surface, pinned: /v1 routing (with the pointer for unversioned callers)
 * and the cursor-pagination contract on GET /v1/events — exact-once iteration,
 * stability under mid-walk inserts, and the 400s for offset and malformed cursors.
 */
class ApiV1ContractIT {

    static CompositionRoot root;
    static Javalin server;
    static HttpClient http;
    static ObjectMapper json;
    static String baseUrl;

    @BeforeAll
    static void start() {
        root = CompositionRoot.create(TestDatabase.config());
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

    @Test
    void cursorWalkReturnsTheWholeCatalogExactlyOnceInKeysetOrder() throws Exception {
        var seeded = Fixtures.smallEvent(root.jdbi(), 2, 2500);
        // two of these share a starts_at on purpose — the id tiebreak is part of the contract
        insertBareEvent(seeded, "Alpha", "2030-01-01T20:00:00Z");
        insertBareEvent(seeded, "Beta", "2030-01-01T20:00:00Z");
        insertBareEvent(seeded, "Gamma", "2030-03-01T20:00:00Z");
        insertBareEvent(seeded, "Delta", "2030-02-01T20:00:00Z");
        insertBareEvent(seeded, "Epsilon", "2029-12-01T20:00:00Z");
        insertBareEvent(seeded, "Zeta", "2030-02-01T20:00:00Z");

        List<Long> expected = root.jdbi().withHandle(h ->
                h.createQuery("select id from events order by starts_at, id").mapTo(Long.class).list());

        List<Long> walked = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            JsonNode page = json.readTree(get("/v1/events?limit=3"
                    + (cursor == null ? "" : "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8))).body());
            page.get("items").forEach(item -> walked.add(item.get("id").asLong()));
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asText();
            pages++;
        } while (cursor != null);

        assertEquals(expected, walked, "every event exactly once, in (starts_at, id) order");
        assertEquals(3, pages, "7 events at limit 3 = 3 pages");
        assertEquals(new HashSet<>(walked).size(), walked.size(), "no duplicates");
    }

    @Test
    void insertsAheadOfTheReaderCannotShiftACursorWalk() throws Exception {
        var seeded = Fixtures.smallEvent(root.jdbi(), 2, 2500);
        for (int i = 0; i < 5; i++) {
            insertBareEvent(seeded, "Original-" + i, "2030-0" + (i + 1) + "-01T20:00:00Z");
        }
        List<Long> before = root.jdbi().withHandle(h ->
                h.createQuery("select id from events order by starts_at, id").mapTo(Long.class).list());

        // read one page, then let a write land at the FRONT of the ordering — the
        // exact move that shifts every offset page — and finish the walk
        JsonNode firstPage = json.readTree(get("/v1/events?limit=2").body());
        List<Long> walked = new ArrayList<>();
        firstPage.get("items").forEach(item -> walked.add(item.get("id").asLong()));
        insertBareEvent(seeded, "FRONT-RUNNER", "2020-01-01T20:00:00Z");

        String cursor = firstPage.get("nextCursor").asText();
        while (cursor != null) {
            JsonNode page = json.readTree(get("/v1/events?limit=2&cursor="
                    + URLEncoder.encode(cursor, StandardCharsets.UTF_8)).body());
            page.get("items").forEach(item -> walked.add(item.get("id").asLong()));
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asText();
        }

        assertEquals(before, walked,
                "rows that existed for the whole walk: exactly once each, none repeated by the insert");
    }

    @Test
    void offsetParameterIsRejectedWithAPointerToCursors() throws Exception {
        Fixtures.smallEvent(root.jdbi(), 2, 2500);
        HttpResponse<String> response = get("/v1/events?limit=5&offset=20");
        assertEquals(400, response.statusCode());
        JsonNode body = json.readTree(response.body());
        assertEquals("VALIDATION_FAILED", body.get("code").asText());
        String fieldMessage = body.get("fields").get(0).toString();
        assertTrue(fieldMessage.contains("offset"), fieldMessage);
        assertTrue(fieldMessage.contains("cursor"), "the 400 must say what to use instead: " + fieldMessage);
    }

    @Test
    void malformedCursorsAre400sNever500s() throws Exception {
        Fixtures.smallEvent(root.jdbi(), 2, 2500);
        // not base64 at all, and valid base64 of garbage — both client errors
        for (String bad : List.of("!!!not-base64!!!",
                Base64.getUrlEncoder().encodeToString("hand-crafted nonsense".getBytes(StandardCharsets.UTF_8)))) {
            HttpResponse<String> response = get("/v1/events?cursor=" + URLEncoder.encode(bad, StandardCharsets.UTF_8));
            assertEquals(400, response.statusCode(), "cursor '" + bad + "'");
            assertEquals("VALIDATION_FAILED", json.readTree(response.body()).get("code").asText());
        }
    }

    @Test
    void unversionedApiPathsGetAPointerToV1() throws Exception {
        HttpResponse<String> response = get("/events?limit=5");
        assertEquals(404, response.statusCode());
        JsonNode body = json.readTree(response.body());
        assertEquals("UNVERSIONED_PATH", body.get("code").asText());
        assertTrue(body.get("message").asText().contains("/v1/events"),
                "the 404 must point at the versioned route: " + body.get("message").asText());
    }

    @Test
    void opsRoutesStayUnversioned() throws Exception {
        assertEquals(200, get("/health").statusCode());
        assertEquals(200, get("/ready").statusCode());
    }

    @Test
    void everyRouteIsVersionedOrADeliberateOpsException() {
        // The versioning rule, enforced against the REAL route table: version what
        // independently-deployed consumers call; only the infrastructure surface
        // (probes, whose consumer deploys atomically with us) stays outside /v1.
        // A new unversioned route either joins this reviewed allowlist or fails here.
        Set<String> opsAllowlist = Set.of("/health", "/ready", "/metrics");

        List<String> routes = server.unsafeConfig().pvt.internalRouter.allHttpHandlers().stream()
                .map(parsed -> parsed.getEndpoint())
                .filter(endpoint -> endpoint.getMethod().isHttpMethod())
                .map(endpoint -> endpoint.getMethod() + " " + endpoint.getPath())
                .toList();
        assertTrue(routes.size() >= 8,
                "route introspection found only " + routes + " — has the router API changed?");

        List<String> offenders = routes.stream()
                .filter(route -> !route.contains(" /v1/"))
                .filter(route -> opsAllowlist.stream().noneMatch(ops -> route.endsWith(" " + ops)))
                .toList();
        assertEquals(List.of(), offenders,
                "unversioned routes that are not deliberate ops exceptions");
    }

    @Test
    void lastPageSignalsTheEndWithANullCursorNotAShortRead() throws Exception {
        Fixtures.smallEvent(root.jdbi(), 2, 2500); // exactly one event
        JsonNode page = json.readTree(get("/v1/events?limit=1").body());
        assertEquals(1, page.get("items").size());
        // the page is FULL — only nextCursor tells the truth about the end
        assertTrue(page.has("nextCursor"), "nextCursor is always present in the body");
        assertTrue(page.get("nextCursor").isNull(), "and null exactly on the last page");
    }

    // --- helpers -------------------------------------------------------------

    /** An event row with a chosen position in the (starts_at, id) ordering; no seats needed for list tests. */
    private static void insertBareEvent(Fixtures.SeededEvent seeded, String name, String startsAt) {
        root.jdbi().useHandle(h -> h.createUpdate("""
                        insert into events (organizer_id, venue_id, name, starts_at, status)
                        values (:org, :venue, :name, :startsAt::timestamptz, 'ON_SALE')
                        """)
                .bind("org", seeded.organizerId())
                .bind("venue", seeded.venueId())
                .bind("name", name)
                .bind("startsAt", startsAt)
                .execute());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
