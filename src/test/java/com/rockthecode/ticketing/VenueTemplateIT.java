package com.rockthecode.ticketing;

import com.fasterxml.jackson.databind.JsonNode;
import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import com.rockthecode.ticketing.domain.EventAvailability;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.OrganizerRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;
import com.rockthecode.ticketing.service.EventService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The S1 refactor's two promises, pinned:
 * 1. geometry is a venue-owned template — two events at one venue share it and sell
 *    the same physical seats independently;
 * 2. the availability contract did not change shape (golden JSON).
 */
class VenueTemplateIT {

    static CompositionRoot root;
    static EventService events;

    @BeforeAll
    static void start() {
        root = CompositionRoot.create(TestDatabase.config());
        events = new EventService(root.readRouter(), root.cacheClient(), root.objectMapper(),
                root.tenantDatasources(), new EventRepository(), new SeatRepository(),
                new SectionRepository(), new OrganizerRepository());
    }

    @AfterAll
    static void stop() {
        root.close();
    }

    @BeforeEach
    void cleanDatabase() {
        Fixtures.truncateAll(root.jdbi());
    }

    @Test
    void twoEventsAtOneVenueShareGeometryButSellIndependently() {
        var first = Fixtures.smallEvent(root.jdbi(), 4, 2500);
        var second = Fixtures.secondEventAtVenue(root.jdbi(), first);

        root.jdbi().useHandle(h -> {
            // one template, two instantiations
            assertEquals(4, h.createQuery("select count(*) from venue_seats").mapTo(Long.class).one(),
                    "physical seats exist once, regardless of event count");
            assertEquals(8, h.createQuery("select count(*) from seats").mapTo(Long.class).one(),
                    "sellable seats exist per event");

            // sell physical seat #1 at the FIRST event only
            h.createUpdate("update seats set status = 'SOLD' where id = :id")
                    .bind("id", first.seatIds().get(0)).execute();

            String secondEventSameChair = h.createQuery("""
                            select status from seats
                            where event_id = :e and venue_seat_id = :vseat
                            """)
                    .bind("e", second.eventId())
                    .bind("vseat", first.venueSeatIds().get(0))
                    .mapTo(String.class).one();
            assertEquals("AVAILABLE", secondEventSameChair,
                    "the same physical chair is sold per show, not globally");
        });

        assertEquals(4, events.getAvailability(first.eventId(), null).availableCapacity() + 1);
        assertEquals(4, events.getAvailability(second.eventId(), null).availableCapacity());
    }

    /**
     * Golden contract test: the S1 schema refactor must be invisible on the wire.
     * If this fails, the API changed shape — clients and k6 would notice.
     */
    @Test
    void availabilityJsonShapeIsUnchangedByTheTemplateRefactor() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 2, 2500);
        Fixtures.standingSection(root.jdbi(), event.eventId(), event.tierId(), 3);

        EventAvailability availability = events.getAvailability(event.eventId(), null);
        JsonNode actual = root.objectMapper().readTree(
                root.objectMapper().writeValueAsString(availability));

        JsonNode expected = root.objectMapper().readTree("""
                {
                  "eventId": 1,
                  "totalCapacity": 5,
                  "availableCapacity": 5,
                  "sections": [
                    {
                      "id": 1,
                      "name": "Floor",
                      "kind": "SEATED",
                      "availableCount": 2,
                      "rows": [
                        {
                          "id": 1,
                          "label": "A",
                          "seats": [
                            {"id": 1, "number": 1, "pricingTierId": 1, "status": "AVAILABLE"},
                            {"id": 2, "number": 2, "pricingTierId": 1, "status": "AVAILABLE"}
                          ]
                        }
                      ]
                    },
                    {
                      "id": 2,
                      "name": "Golden Circle",
                      "kind": "STANDING",
                      "availableCount": 3,
                      "rows": [],
                      "standing": {"capacity": 3, "sold": 0, "held": 0, "remaining": 3, "priceMinorUnits": 2500}
                    }
                  ]
                }
                """);
        assertEquals(expected, actual, "availability JSON must be byte-shape identical to S0");
    }
}
