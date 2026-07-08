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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The checkout path end-to-end over real HTTP against real Postgres and the REAL
 * payment-sim: login -> claim -> charge -> settle, including declines, the
 * gateway-down PENDING leak (deliberate S0 behavior, pinned by test), and the
 * error contract (401/402/404/409/400/502) with correlation-id echo.
 */
class BookingFlowIT {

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
    void loginThenBookingIsConfirmedAndPaid() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 5, 2500);
        Fixtures.customer(root.jdbi(), "ada@test.com");

        HttpResponse<String> login = post("/auth/login",
                """
                {"email": "ada@test.com", "password": "%s"}
                """.formatted(Fixtures.PASSWORD), null);
        assertEquals(200, login.statusCode());
        String token = json.readTree(login.body()).get("token").asText();

        List<Long> toBook = event.seatIds().subList(0, 2);
        HttpResponse<String> response = post(
                "/events/" + event.eventId() + "/bookings",
                """
                {"seatIds": [%d, %d]}
                """.formatted(toBook.get(0), toBook.get(1)), token);

        assertEquals(201, response.statusCode());
        JsonNode body = json.readTree(response.body());
        assertEquals("CONFIRMED", body.get("status").asText());
        assertEquals(5000, body.get("totalMinorUnits").asLong());
        long bookingId = body.get("bookingId").asLong();

        root.jdbi().useHandle(h -> {
            List<String> statuses = h.createQuery("select status from seats where id in (<ids>) order by id")
                    .bindList("ids", toBook)
                    .mapTo(String.class).list();
            assertEquals(List.of("SOLD", "SOLD"), statuses);

            assertEquals("CONFIRMED", h.createQuery("select status from bookings where id = :id")
                    .bind("id", bookingId).mapTo(String.class).one());

            long payments = h.createQuery(
                            "select count(*) from payments where booking_id = :id and status = 'SUCCEEDED'")
                    .bind("id", bookingId).mapTo(Long.class).one();
            assertEquals(1, payments, "exactly one successful charge recorded");
        });

        // and the customer can see it
        HttpResponse<String> mine = get("/me/bookings", token);
        assertEquals(200, mine.statusCode());
        JsonNode bookings = json.readTree(mine.body());
        assertEquals(1, bookings.size());
        assertEquals("CONFIRMED", bookings.get(0).get("status").asText());
    }

    @Test
    void bookingWithoutTokenReturns401() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        HttpResponse<String> response = post("/events/" + event.eventId() + "/bookings",
                bookingBody(event.seatIds().get(0)), null);
        assertEquals(401, response.statusCode());
        assertEquals("UNAUTHORIZED", json.readTree(response.body()).get("code").asText());
    }

    @Test
    void wrongPasswordReturns401() throws Exception {
        Fixtures.customer(root.jdbi(), "ada@test.com");
        HttpResponse<String> login = post("/auth/login",
                """
                {"email": "ada@test.com", "password": "wrong"}
                """, null);
        assertEquals(401, login.statusCode());
    }

    @Test
    void declinedPaymentReleasesSeatsAndRecordsFailure() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("grace@test.com");
        long seat = event.seatIds().get(0);

        TestPaymentSim.get().setDeclineRate(1.0);
        HttpResponse<String> response = post("/events/" + event.eventId() + "/bookings",
                bookingBody(seat), token);

        assertEquals(402, response.statusCode());
        assertEquals("PAYMENT_DECLINED", json.readTree(response.body()).get("code").asText());

        root.jdbi().useHandle(h -> {
            assertEquals("AVAILABLE", h.createQuery("select status from seats where id = :id")
                    .bind("id", seat).mapTo(String.class).one());
            assertEquals("FAILED", h.createQuery("select status from bookings order by id desc limit 1")
                    .mapTo(String.class).one());
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'DECLINED'")
                    .mapTo(Long.class).one());
            assertEquals(0, h.createQuery("select count(*) from booking_seats")
                    .mapTo(Long.class).one(), "ticket lines removed on decline");
        });

        // the seat is bookable again once the gateway says yes
        TestPaymentSim.get().setDeclineRate(0.0);
        assertEquals(201, post("/events/" + event.eventId() + "/bookings",
                bookingBody(seat), token).statusCode());
    }

    /**
     * Pins the DELIBERATE S0 naivety: gateway unreachable -> 502, booking stays
     * PENDING, seats stay claimed with no expiry. Station S5 exists to change this
     * test's expectations.
     */
    @Test
    void gatewayDownLeavesPendingBookingHoldingSeats() throws Exception {
        try (CompositionRoot deadGatewayRoot = CompositionRoot.create(TestDatabase.config())) {
            Javalin deadServer = App.buildServer(deadGatewayRoot).start(0);
            try {
                var event = Fixtures.smallEvent(deadGatewayRoot.jdbi(), 3, 2500);
                long customerId = Fixtures.customer(deadGatewayRoot.jdbi(), "leak@test.com");
                String token = deadGatewayRoot.sessionStore().create(customerId);
                long seat = event.seatIds().get(0);

                HttpRequest request = HttpRequest.newBuilder(
                                URI.create("http://localhost:" + deadServer.port()
                                        + "/events/" + event.eventId() + "/bookings"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + token)
                        .POST(HttpRequest.BodyPublishers.ofString(bookingBody(seat)))
                        .build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

                assertEquals(502, response.statusCode());
                assertEquals("PAYMENT_UNAVAILABLE", json.readTree(response.body()).get("code").asText());

                deadGatewayRoot.jdbi().useHandle(h -> {
                    assertEquals("PENDING", h.createQuery("select status from bookings order by id desc limit 1")
                            .mapTo(String.class).one());
                    assertEquals("SOLD", h.createQuery("select status from seats where id = :id")
                            .bind("id", seat).mapTo(String.class).one(),
                            "seat leaked by design: claimed by a PENDING booking with no sweeper");
                });
            } finally {
                deadServer.stop();
            }
        }
    }

    @Test
    void bookingAnAlreadySoldSeatReturns409AndWritesNothing() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);

        assertEquals(201, post("/events/" + event.eventId() + "/bookings", bookingBody(seat), token).statusCode());

        HttpResponse<String> second = post("/events/" + event.eventId() + "/bookings", bookingBody(seat), token);
        assertEquals(409, second.statusCode());
        JsonNode body = json.readTree(second.body());
        assertEquals("SEAT_ALREADY_SOLD", body.get("code").asText());
        assertTrue(body.hasNonNull("traceId"));

        root.jdbi().useHandle(h -> {
            long bookings = h.createQuery("select count(*) from bookings").mapTo(Long.class).one();
            assertEquals(1, bookings, "conflicting claim must be rolled back");
        });
    }

    @Test
    void standingTicketsBookAgainstCapacityAndConflictWhenFull() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long sectionId = Fixtures.standingSection(root.jdbi(), event.eventId(), event.tierId(), 3);
        String token = loginAs("ada@test.com");

        HttpResponse<String> first = post("/events/" + event.eventId() + "/bookings",
                """
                {"standing": [{"sectionId": %d, "quantity": 2}]}
                """.formatted(sectionId), token);
        assertEquals(201, first.statusCode());
        JsonNode confirmation = json.readTree(first.body());
        assertEquals(5000, confirmation.get("totalMinorUnits").asLong());
        assertEquals("CONFIRMED", confirmation.get("status").asText());

        HttpResponse<String> availability = get("/events/" + event.eventId() + "/availability", null);
        JsonNode standingSection = null;
        for (JsonNode section : json.readTree(availability.body()).get("sections")) {
            if (section.get("kind").asText().equals("STANDING")) {
                standingSection = section;
            }
        }
        assertEquals(1, standingSection.get("standing").get("remaining").asInt());
        // the section's OWN tier price ships with the availability payload
        assertEquals(2500, standingSection.get("standing").get("priceMinorUnits").asInt());

        HttpResponse<String> second = post("/events/" + event.eventId() + "/bookings",
                """
                {"standing": [{"sectionId": %d, "quantity": 2}]}
                """.formatted(sectionId), token);
        assertEquals(409, second.statusCode());
        assertEquals("STANDING_SOLD_OUT", json.readTree(second.body()).get("code").asText());
    }

    @Test
    void unknownEventReturnsStructured404WithInboundCorrelationId() throws Exception {
        String token = loginAs("ada@test.com");
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/events/999999/bookings"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .header("X-Correlation-Id", "test-trace-123")
                .POST(HttpRequest.BodyPublishers.ofString(bookingBody(1)))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(404, response.statusCode());
        assertEquals("test-trace-123", response.headers().firstValue("X-Correlation-Id").orElseThrow());
        JsonNode body = json.readTree(response.body());
        assertEquals("NOT_FOUND", body.get("code").asText());
        assertEquals("test-trace-123", body.get("traceId").asText());
    }

    @Test
    void invalidBodyReturns400WithFieldDetail() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");

        HttpResponse<String> response = post("/events/" + event.eventId() + "/bookings",
                """
                {"seatIds": []}
                """, token);

        assertEquals(400, response.statusCode());
        JsonNode body = json.readTree(response.body());
        assertEquals("VALIDATION_FAILED", body.get("code").asText());
        List<String> fields = body.get("fields").findValuesAsText("field");
        assertTrue(fields.contains("request"), "expected request-level field error, got " + fields);
    }

    // --- helpers -------------------------------------------------------------

    /** Most tests mint a token directly; loginThenBookingIsConfirmedAndPaid covers the HTTP login. */
    private String loginAs(String email) {
        long customerId = Fixtures.customer(root.jdbi(), email);
        return root.sessionStore().create(customerId);
    }

    private static String bookingBody(long seatId) {
        return """
                {"seatIds": [%d]}
                """.formatted(seatId);
    }

    private HttpResponse<String> post(String path, String body, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
