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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The booking path end-to-end over real HTTP against real Postgres:
 * request in -> service transaction -> seats SOLD + booking rows -> response out,
 * including the error contract (400/404/409) and the correlation-id echo.
 */
class BookingFlowIT {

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
    void bookingMarksSeatsSoldAndCreatesBookingRow() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 5, 2500);
        List<Long> toBook = event.seatIds().subList(0, 2);

        HttpResponse<String> response = post(
                "/events/" + event.eventId() + "/bookings",
                """
                {"customerName": "Ada Lovelace", "seatIds": [%d, %d]}
                """.formatted(toBook.get(0), toBook.get(1)));

        assertEquals(201, response.statusCode());
        JsonNode body = json.readTree(response.body());
        assertEquals(event.eventId(), body.get("eventId").asLong());
        assertEquals(5000, body.get("totalMinorUnits").asLong());
        long bookingId = body.get("bookingId").asLong();

        root.jdbi().useHandle(h -> {
            List<String> statuses = h.createQuery("select status from seats where id in (<ids>) order by id")
                    .bindList("ids", toBook)
                    .mapTo(String.class).list();
            assertEquals(List.of("SOLD", "SOLD"), statuses);

            long bookingCount = h.createQuery("select count(*) from bookings where id = :id")
                    .bind("id", bookingId).mapTo(Long.class).one();
            assertEquals(1, bookingCount);

            List<Long> bookedSeatIds = h.createQuery(
                            "select seat_id from booking_seats where booking_id = :id order by seat_id")
                    .bind("id", bookingId).mapTo(Long.class).list();
            assertEquals(toBook, bookedSeatIds);

            long untouched = h.createQuery(
                            "select count(*) from seats where event_id = :e and status = 'AVAILABLE'")
                    .bind("e", event.eventId()).mapTo(Long.class).one();
            assertEquals(3, untouched);
        });
    }

    @Test
    void bookingAnAlreadySoldSeatReturns409AndWritesNothing() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long seat = event.seatIds().get(0);

        assertEquals(201, post("/events/" + event.eventId() + "/bookings",
                bookingBody(seat)).statusCode());

        HttpResponse<String> second = post("/events/" + event.eventId() + "/bookings",
                bookingBody(seat));
        assertEquals(409, second.statusCode());
        JsonNode body = json.readTree(second.body());
        assertEquals("SEAT_ALREADY_SOLD", body.get("code").asText());
        assertTrue(body.hasNonNull("traceId"));

        root.jdbi().useHandle(h -> {
            long bookings = h.createQuery("select count(*) from bookings").mapTo(Long.class).one();
            assertEquals(1, bookings, "conflicting booking must be rolled back");
        });
    }

    @Test
    void unknownEventReturnsStructured404WithInboundCorrelationId() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/events/999999/bookings"))
                .header("Content-Type", "application/json")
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

        HttpResponse<String> response = post("/events/" + event.eventId() + "/bookings",
                """
                {"customerName": "", "seatIds": []}
                """);

        assertEquals(400, response.statusCode());
        JsonNode body = json.readTree(response.body());
        assertEquals("VALIDATION_FAILED", body.get("code").asText());
        List<String> fields = body.get("fields").findValuesAsText("field");
        assertTrue(fields.contains("customerName"), "expected customerName field error, got " + fields);
        // empty seatIds + no standing tickets = nothing requested
        assertTrue(fields.contains("request"), "expected request-level field error, got " + fields);
    }

    @Test
    void standingTicketsBookAgainstCapacityAndConflictWhenFull() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long sectionId = Fixtures.standingSection(root.jdbi(), event.eventId(), event.tierId(), 3);

        HttpResponse<String> first = post("/events/" + event.eventId() + "/bookings",
                """
                {"customerName": "Ada Lovelace", "standing": [{"sectionId": %d, "quantity": 2}]}
                """.formatted(sectionId));
        assertEquals(201, first.statusCode());
        JsonNode confirmation = json.readTree(first.body());
        assertEquals(5000, confirmation.get("totalMinorUnits").asLong());
        assertEquals(2, confirmation.get("standing").get(0).get("quantity").asInt());

        // availability reflects the sale: capacity 3, sold 2, remaining 1
        HttpResponse<String> availability = get("/events/" + event.eventId() + "/availability");
        JsonNode standingSection = null;
        for (JsonNode section : json.readTree(availability.body()).get("sections")) {
            if (section.get("kind").asText().equals("STANDING")) {
                standingSection = section;
            }
        }
        assertEquals(1, standingSection.get("standing").get("remaining").asInt());
        assertEquals(2, standingSection.get("standing").get("sold").asInt());

        // asking for 2 with 1 remaining is a capacity conflict, and nothing is written
        HttpResponse<String> second = post("/events/" + event.eventId() + "/bookings",
                """
                {"customerName": "Grace Hopper", "standing": [{"sectionId": %d, "quantity": 2}]}
                """.formatted(sectionId));
        assertEquals(409, second.statusCode());
        assertEquals("STANDING_SOLD_OUT", json.readTree(second.body()).get("code").asText());

        root.jdbi().useHandle(h -> {
            long tickets = h.createQuery("select count(*) from standing_tickets where section_id = :s")
                    .bind("s", sectionId).mapTo(Long.class).one();
            assertEquals(2, tickets, "conflicting booking must be rolled back");
        });
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String bookingBody(long seatId) {
        return """
                {"customerName": "Grace Hopper", "seatIds": [%d]}
                """.formatted(seatId);
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
