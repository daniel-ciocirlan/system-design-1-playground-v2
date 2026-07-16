package com.rockthecode.ticketing;

import com.fasterxml.jackson.databind.ObjectMapper;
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

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The second consumer type, pinned: partner tokens authenticate machine callers,
 * resolve to the partner's service-account customer, and are revocable via the
 * status column — with 401 (unknown) and 403 (known, refused) kept distinct.
 */
class PartnerAuthIT {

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

    @Test
    void aPartnerTokenBooksThroughItsServiceAccount() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long serviceCustomerId = Fixtures.partner(root.jdbi(), "TestHub", "tk_test_valid_0123456789", "ACTIVE");

        HttpResponse<String> response = book(event.eventId(), event.seatIds().get(0), "tk_test_valid_0123456789");
        assertEquals(201, response.statusCode());

        root.jdbi().useHandle(h -> assertEquals(serviceCustomerId,
                h.createQuery("select customer_id from bookings order by id desc limit 1")
                        .mapTo(Long.class).one(),
                "the booking belongs to the partner's service account"));
    }

    @Test
    void aDisabledPartnerIsForbiddenNotUnauthorized() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        Fixtures.partner(root.jdbi(), "OldHub", "tk_test_disabled_0123456", "DISABLED");

        HttpResponse<String> response = book(event.eventId(), event.seatIds().get(0), "tk_test_disabled_0123456");
        assertEquals(403, response.statusCode(), "we KNOW this token — the answer is no, not who-are-you");
        assertEquals("FORBIDDEN", json.readTree(response.body()).get("code").asText());
    }

    @Test
    void anUnknownTokenIs401() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        HttpResponse<String> response = book(event.eventId(), event.seatIds().get(0), "tk_test_never_issued_000");
        assertEquals(401, response.statusCode());
        assertEquals("UNAUTHORIZED", json.readTree(response.body()).get("code").asText());
    }

    @Test
    void aPartnerTokenAnswersAuthMe() throws Exception {
        Fixtures.partner(root.jdbi(), "WhoAmI", "tk_test_whoami_012345678", "ACTIVE");
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/auth/me"))
                .header("Authorization", "Bearer tk_test_whoami_012345678")
                .GET().build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals("WhoAmI (service account)", json.readTree(response.body()).get("fullName").asText());
    }

    private HttpResponse<String> book(long eventId, long seatId, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/v1/events/" + eventId + "/bookings"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString("{\"seatIds\": [" + seatId + "]}"))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
