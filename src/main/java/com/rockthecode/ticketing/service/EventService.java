package com.rockthecode.ticketing.service;

import com.rockthecode.ticketing.domain.Event;
import com.rockthecode.ticketing.domain.EventAvailability;
import com.rockthecode.ticketing.domain.EventDetail;
import com.rockthecode.ticketing.domain.SeatStatus;
import com.rockthecode.ticketing.domain.SectionKind;
import com.rockthecode.ticketing.db.ReadRouter;
import com.rockthecode.ticketing.repository.EventRepository;
import com.rockthecode.ticketing.repository.OrganizerRepository;
import com.rockthecode.ticketing.repository.SeatRepository;
import com.rockthecode.ticketing.repository.SectionRepository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-side business logic. The service owns database access scope: each public
 * method acquires ONE handle (connection) and passes it down to repositories, so
 * a request never fans out into several pool checkouts.
 *
 * why: reads use one handle rather than a transaction — each is a consistent
 * single-snapshot read set and needs no rollback semantics. The interesting,
 * service-owned transaction boundary is in {@link BookingService}.
 *
 * Since S9 these reads go through the {@link ReadRouter}: depending on
 * reads.route they run on the primary or on the streaming replica — the same
 * SQL either way, the router only decides which pool the handle comes from.
 */
public final class EventService {

    private final ReadRouter reads;
    private final EventRepository events;
    private final SeatRepository seats;
    private final SectionRepository sections;
    private final OrganizerRepository organizers;

    public EventService(ReadRouter reads, EventRepository events, SeatRepository seats,
                        SectionRepository sections, OrganizerRepository organizers) {
        this.reads = reads;
        this.events = events;
        this.seats = seats;
        this.sections = sections;
        this.organizers = organizers;
    }

    /** One page of events plus whether another page exists after it. */
    public record EventSlice(List<Event> items, boolean hasMore) {}

    public EventSlice listEvents(int limit, Instant afterStartsAt, Long afterId, String consistencyToken) {
        return reads.read(consistencyToken, handle -> {
            // why: fetch one row beyond the page — its presence answers "is there a
            // next page?" without a COUNT query or a trailing empty page.
            List<Event> rows = events.listPage(handle, afterStartsAt, afterId, limit + 1);
            boolean hasMore = rows.size() > limit;
            return new EventSlice(hasMore ? List.copyOf(rows.subList(0, limit)) : rows, hasMore);
        });
    }

    public EventDetail getEvent(long eventId, String consistencyToken) {
        return reads.read(consistencyToken, handle -> {
            Event event = events.findById(handle, eventId)
                    .orElseThrow(() -> new NotFoundException("event " + eventId + " not found"));
            return new EventDetail(
                    event.id(), event.organizerId(), event.name(), event.venueName(),
                    event.startsAt(), event.status(),
                    events.sectionSummaries(handle, eventId),
                    events.tiersForEvent(handle, eventId));
        });
    }

    public EventAvailability getAvailability(long eventId, String consistencyToken) {
        return reads.read(consistencyToken, handle -> {
            events.findById(handle, eventId)
                    .orElseThrow(() -> new NotFoundException("event " + eventId + " not found"));
            return assemble(eventId,
                    sections.sectionsForEvent(handle, eventId),
                    sections.standingSoldForEvent(handle, eventId),
                    sections.standingHeldForEvent(handle, eventId),
                    seats.availabilityRows(handle, eventId));
        });
    }

    public List<Event> eventsForOrganizer(long organizerId, String consistencyToken) {
        return reads.read(consistencyToken, handle -> {
            if (!organizers.exists(handle, organizerId)) {
                throw new NotFoundException("organizer " + organizerId + " not found");
            }
            return events.listByOrganizer(handle, organizerId);
        });
    }

    /**
     * Builds the section list in section order: seated sections get their seat map
     * (folded from the flat, ordered seat rows), standing sections get capacity math.
     */
    private static EventAvailability assemble(long eventId,
                                              List<SectionRepository.SectionInfo> sectionInfos,
                                              Map<Long, Integer> standingSold,
                                              Map<Long, Integer> standingHeld,
                                              List<SeatRepository.AvailabilityRow> seatRows) {
        // fold the flat seat rows into per-section accumulators, keeping SQL ordering
        Map<Long, SectionAccumulator> seatMap = new LinkedHashMap<>();
        for (SeatRepository.AvailabilityRow row : seatRows) {
            SectionAccumulator acc = seatMap.computeIfAbsent(row.sectionId(), id -> new SectionAccumulator());
            acc.rows
                    .computeIfAbsent(row.rowId(), id -> new RowAccumulator(row.rowLabel()))
                    .seats.add(new EventAvailability.SeatView(
                            row.seatId(), row.seatNumber(), row.pricingTierId(), row.status()));
            acc.seatCount++;
            if (row.status() == SeatStatus.AVAILABLE) {
                acc.availableSeats++;
            }
        }

        List<EventAvailability.SectionAvailability> sectionModels = new ArrayList<>(sectionInfos.size());
        int totalCapacity = 0;
        int availableCapacity = 0;
        for (SectionRepository.SectionInfo info : sectionInfos) {
            if (info.kind() == SectionKind.STANDING) {
                int capacity = info.standingCapacity();
                int sold = standingSold.getOrDefault(info.id(), 0);
                // held capacity is spoken for but not yet paid for — it comes back
                // if the hold expires, so it is neither available nor sold
                int held = standingHeld.getOrDefault(info.id(), 0);
                int remaining = Math.max(0, capacity - sold - held);
                sectionModels.add(new EventAvailability.SectionAvailability(
                        info.id(), info.name(), SectionKind.STANDING, remaining, List.of(),
                        new EventAvailability.StandingAvailability(capacity, sold, held, remaining,
                                info.priceMinorUnits())));
                totalCapacity += capacity;
                availableCapacity += remaining;
            } else {
                SectionAccumulator acc = seatMap.getOrDefault(info.id(), new SectionAccumulator());
                List<EventAvailability.RowAvailability> rowModels = new ArrayList<>(acc.rows.size());
                for (Map.Entry<Long, RowAccumulator> rowEntry : acc.rows.entrySet()) {
                    rowModels.add(new EventAvailability.RowAvailability(
                            rowEntry.getKey(), rowEntry.getValue().label, rowEntry.getValue().seats));
                }
                sectionModels.add(new EventAvailability.SectionAvailability(
                        info.id(), info.name(), SectionKind.SEATED, acc.availableSeats, rowModels, null));
                totalCapacity += acc.seatCount;
                availableCapacity += acc.availableSeats;
            }
        }
        return new EventAvailability(eventId, totalCapacity, availableCapacity, sectionModels);
    }

    private static final class SectionAccumulator {
        final Map<Long, RowAccumulator> rows = new LinkedHashMap<>();
        int seatCount;
        int availableSeats;
    }

    private static final class RowAccumulator {
        final String label;
        final List<EventAvailability.SeatView> seats = new ArrayList<>();

        RowAccumulator(String label) {
            this.label = label;
        }
    }
}
