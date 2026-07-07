package com.rockthecode.ticketing;

import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import com.rockthecode.ticketing.domain.SeatStatus;
import com.rockthecode.ticketing.repository.SeatRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The repository seam: availability SQL against seeded data in real Postgres.
 * Verifies both the flat query and the status counts it must agree with.
 */
class AvailabilityRepositoryIT {

    static CompositionRoot root;
    static SeatRepository seats;

    @BeforeAll
    static void start() {
        root = CompositionRoot.create(TestDatabase.config());
        seats = new SeatRepository();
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
    void availabilityRowsAndCountsAgreeWithSoldState() {
        var event = Fixtures.smallEvent(root.jdbi(), 20, 3000);
        List<Long> soldSeats = event.seatIds().subList(0, 7);
        root.jdbi().useHandle(h -> h.createUpdate("update seats set status = 'SOLD' where id in (<ids>)")
                .bindList("ids", soldSeats)
                .execute());

        root.jdbi().useHandle(h -> {
            List<SeatRepository.AvailabilityRow> rows = seats.availabilityRows(h, event.eventId());
            assertEquals(20, rows.size(), "every seat of the event appears exactly once");

            long soldInRows = rows.stream().filter(r -> r.status() == SeatStatus.SOLD).count();
            assertEquals(7, soldInRows);

            assertEquals(13, seats.countByStatus(h, event.eventId(), SeatStatus.AVAILABLE));
            assertEquals(7, seats.countByStatus(h, event.eventId(), SeatStatus.SOLD));

            // the query is ordered: section id, row id, seat number
            List<Integer> seatNumbers = rows.stream().map(SeatRepository.AvailabilityRow::seatNumber).toList();
            List<Integer> sorted = seatNumbers.stream().sorted().toList();
            assertEquals(sorted, seatNumbers);
        });
    }

    @Test
    void availabilityIsScopedToTheRequestedEvent() {
        var eventA = Fixtures.smallEvent(root.jdbi(), 5, 2000);
        var eventB = Fixtures.smallEvent(root.jdbi(), 8, 2000);

        root.jdbi().useHandle(h -> {
            assertEquals(5, seats.availabilityRows(h, eventA.eventId()).size());
            assertEquals(8, seats.availabilityRows(h, eventB.eventId()).size());
        });
    }
}
