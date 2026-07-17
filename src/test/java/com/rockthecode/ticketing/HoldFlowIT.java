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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hold lifecycle, pinned: exclusive claim with a deadline; atomic ownership
 * transfer at confirm; inventory returned on release and on expiry (the fix for
 * the seats-stuck-in-limbo leak); natural idempotency through the hold's state.
 */
class HoldFlowIT {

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
        TestPaymentSim.resetKnobs();
    }

    @Test
    void holdThenConfirmTransfersOwnershipAtomically() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 5, 2500);
        long sectionId = Fixtures.standingSection(root.jdbi(), event.eventId(), event.tierId(), 10);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);

        HttpResponse<String> held = post("/v1/events/" + event.eventId() + "/holds",
                "{\"seatIds\": [%d], \"standing\": [{\"sectionId\": %d, \"quantity\": 2}]}"
                        .formatted(seat, sectionId), token);
        assertEquals(201, held.statusCode());
        JsonNode hold = json.readTree(held.body());
        long holdId = hold.get("holdId").asLong();
        assertEquals(3 * 2500, hold.get("totalMinorUnits").asLong());

        // availability reflects the hold: seat HELD, standing capacity spoken for
        JsonNode availability = json.readTree(get("/v1/events/" + event.eventId() + "/availability").body());
        assertEquals(4 + 8, availability.get("availableCapacity").asInt(),
                "1 held seat and 2 held standing tickets are not available");

        HttpResponse<String> confirmed = post("/v1/holds/" + holdId + "/confirm", "", token);
        assertEquals(201, confirmed.statusCode());
        JsonNode confirmation = json.readTree(confirmed.body());
        assertEquals("CONFIRMED", confirmation.get("status").asText());
        assertEquals(3 * 2500, confirmation.get("totalMinorUnits").asLong());

        root.jdbi().useHandle(h -> {
            assertEquals("SOLD", h.createQuery("select status from seats where id = :id")
                    .bind("id", seat).mapTo(String.class).one());
            assertEquals("CONFIRMED", h.createQuery("select status from holds where id = :id")
                    .bind("id", holdId).mapTo(String.class).one());
            assertEquals(2, h.createQuery("select count(*) from standing_tickets").mapTo(Long.class).one());
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                    .mapTo(Long.class).one());
            assertEquals(0, h.createQuery("select count(*) from hold_seats").mapTo(Long.class).one(),
                    "line rows leave with the ACTIVE state");
        });
    }

    @Test
    void confirmingAnExpiredHoldIsA409() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long holdId = createHold(event.eventId(), event.seatIds().get(0), token);

        root.jdbi().useHandle(h -> h.execute(
                "update holds set expires_at = now() - interval '1 minute' where id = " + holdId));

        HttpResponse<String> confirmed = post("/v1/holds/" + holdId + "/confirm", "", token);
        assertEquals(409, confirmed.statusCode());
        assertEquals("HOLD_NOT_ACTIVE", json.readTree(confirmed.body()).get("code").asText());
        root.jdbi().useHandle(h -> assertEquals(0,
                h.createQuery("select count(*) from payments").mapTo(Long.class).one(),
                "an expired hold never reaches the gateway"));
    }

    @Test
    void twoHoldsCannotCoverTheSameSeat() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);

        assertEquals(201, post("/v1/events/" + event.eventId() + "/holds",
                "{\"seatIds\": [%d]}".formatted(seat), token).statusCode());
        HttpResponse<String> second = post("/v1/events/" + event.eventId() + "/holds",
                "{\"seatIds\": [%d]}".formatted(seat), token);
        assertEquals(409, second.statusCode());
        assertEquals("SEAT_ALREADY_HELD", json.readTree(second.body()).get("code").asText());
    }

    @Test
    void directlyBookingAHeldSeatIsA409() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);
        createHold(event.eventId(), seat, token);

        HttpResponse<String> booked = post("/v1/events/" + event.eventId() + "/bookings",
                "{\"seatIds\": [%d]}".formatted(seat), token);
        assertEquals(409, booked.statusCode());
        assertEquals("SEAT_ALREADY_HELD", json.readTree(booked.body()).get("code").asText());
    }

    @Test
    void standingHoldsCountAgainstCapacity() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long sectionId = Fixtures.standingSection(root.jdbi(), event.eventId(), event.tierId(), 3);
        String token = loginAs("ada@test.com");

        assertEquals(201, post("/v1/events/" + event.eventId() + "/holds",
                "{\"standing\": [{\"sectionId\": %d, \"quantity\": 2}]}".formatted(sectionId), token).statusCode());

        HttpResponse<String> tooMany = post("/v1/events/" + event.eventId() + "/bookings",
                "{\"standing\": [{\"sectionId\": %d, \"quantity\": 2}]}".formatted(sectionId), token);
        assertEquals(409, tooMany.statusCode());
        assertEquals("STANDING_SOLD_OUT", json.readTree(tooMany.body()).get("code").asText());

        assertEquals(201, post("/v1/events/" + event.eventId() + "/bookings",
                "{\"standing\": [{\"sectionId\": %d, \"quantity\": 1}]}".formatted(sectionId), token).statusCode());
    }

    @Test
    void releaseReturnsInventoryAndIsIdempotent() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);
        long holdId = createHold(event.eventId(), seat, token);

        assertEquals(204, delete("/v1/holds/" + holdId, token).statusCode());
        root.jdbi().useHandle(h -> assertEquals("AVAILABLE",
                h.createQuery("select status from seats where id = :id").bind("id", seat)
                        .mapTo(String.class).one()));
        assertEquals(204, delete("/v1/holds/" + holdId, token).statusCode(), "release is idempotent");

        // and the freed seat sells normally
        assertEquals(201, post("/v1/events/" + event.eventId() + "/bookings",
                "{\"seatIds\": [%d]}".formatted(seat), token).statusCode());
    }

    @Test
    void theSweeperReturnsExpiredHoldsInventory() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);
        long holdId = createHold(event.eventId(), seat, token);

        // abandoned: the customer walked away; time passes
        root.jdbi().useHandle(h -> h.execute(
                "update holds set expires_at = now() - interval '1 minute' where id = " + holdId));
        root.sweeper().runOnce();

        root.jdbi().useHandle(h -> {
            assertEquals("EXPIRED", h.createQuery("select status from holds where id = :id")
                    .bind("id", holdId).mapTo(String.class).one());
            assertEquals("AVAILABLE", h.createQuery("select status from seats where id = :id")
                    .bind("id", seat).mapTo(String.class).one());
        });
        // the leak is closed: the event can still sell out
        assertEquals(201, post("/v1/events/" + event.eventId() + "/bookings",
                "{\"seatIds\": [%d]}".formatted(seat), token).statusCode());
    }

    @Test
    void confirmingTwiceReturnsTheSameBooking() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long holdId = createHold(event.eventId(), event.seatIds().get(0), token);

        JsonNode first = json.readTree(post("/v1/holds/" + holdId + "/confirm", "", token).body());
        HttpResponse<String> again = post("/v1/holds/" + holdId + "/confirm", "", token);
        assertEquals(201, again.statusCode());
        JsonNode second = json.readTree(again.body());
        assertEquals(first.get("bookingId").asLong(), second.get("bookingId").asLong(),
                "the hold id is the intent's identity — same hold, same booking");
        root.jdbi().useHandle(h -> assertEquals(1,
                h.createQuery("select count(*) from payments").mapTo(Long.class).one(), "one charge"));
    }

    @Test
    void aDeclineKeepsTheHoldAliveForAnotherTry() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);
        long holdId = createHold(event.eventId(), seat, token);

        TestPaymentSim.get().setDeclineRate(1.0);
        assertEquals(402, post("/v1/holds/" + holdId + "/confirm", "", token).statusCode());
        root.jdbi().useHandle(h -> {
            assertEquals("ACTIVE", h.createQuery("select status from holds where id = :id")
                    .bind("id", holdId).mapTo(String.class).one(), "the hold survives a decline");
            assertEquals("HELD", h.createQuery("select status from seats where id = :id")
                    .bind("id", seat).mapTo(String.class).one(), "the seat never left the hold");
        });

        // card fixed: same hold confirms fine within its TTL
        TestPaymentSim.get().setDeclineRate(0.0);
        assertEquals(201, post("/v1/holds/" + holdId + "/confirm", "", token).statusCode());
    }

    // --- helpers -------------------------------------------------------------

    private long createHold(long eventId, long seatId, String token) throws Exception {
        HttpResponse<String> response = post("/v1/events/" + eventId + "/holds",
                "{\"seatIds\": [%d]}".formatted(seatId), token);
        assertEquals(201, response.statusCode());
        return json.readTree(response.body()).get("holdId").asLong();
    }

    private String loginAs(String email) {
        long customerId = Fixtures.customer(root.jdbi(), email);
        return root.sessionStore().create(customerId);
    }

    private HttpResponse<String> post(String path, String body, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(String path, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Authorization", "Bearer " + token)
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
