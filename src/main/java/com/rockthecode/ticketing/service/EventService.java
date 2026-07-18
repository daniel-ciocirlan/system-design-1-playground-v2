package com.rockthecode.ticketing.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.cache.CacheClient;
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
import com.rockthecode.ticketing.tenancy.TenantDatasources;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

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
 *
 * Since S10 the two HOT reads (availability, event detail) are cache-aside via
 * {@link CacheClient}: what gets cached is the serialized RESPONSE (a cache
 * stores representations, not objects), keyed avail:{id} / event:{id}. A read
 * carrying a consistency token bypasses the cache entirely — a cache entry
 * carries no proof of freshness, so it cannot honor one.
 */
public final class EventService {

    private final ReadRouter reads;
    private final CacheClient cache;
    private final ObjectMapper objectMapper;
    private final TenantDatasources tenants;
    private final EventRepository events;
    private final SeatRepository seats;
    private final SectionRepository sections;
    private final OrganizerRepository organizers;

    public EventService(ReadRouter reads, CacheClient cache, ObjectMapper objectMapper,
                        TenantDatasources tenants, EventRepository events, SeatRepository seats,
                        SectionRepository sections, OrganizerRepository organizers) {
        this.reads = reads;
        this.cache = cache;
        this.objectMapper = objectMapper;
        this.tenants = tenants;
        this.events = events;
        this.seats = seats;
        this.sections = sections;
        this.organizers = organizers;
    }

    static String availabilityKey(long eventId) {
        return "avail:" + eventId;
    }

    static String eventKey(long eventId) {
        return "event:" + eventId;
    }

    /** The availability response, cache-aside. This is what the controller serves. */
    public String getAvailabilityJson(long eventId, String consistencyToken) {
        if (consistencyToken != null && cache.enabled()) {
            // RYW outranks the cache: the entry might predate the caller's write
            cache.recordBypass();
            return toJson(getAvailability(eventId, consistencyToken));
        }
        // the fill reads at-or-past the key's freshness floor — the S9 token
        // machinery, reused: the floor is "the cache's own last known write"
        return cache.readThrough(availabilityKey(eventId),
                floor -> toJson(getAvailability(eventId, floor)));
    }

    /** The event-detail response, cache-aside — same policy as availability. */
    public String getEventJson(long eventId, String consistencyToken) {
        if (consistencyToken != null && cache.enabled()) {
            cache.recordBypass();
            return toJson(getEvent(eventId, consistencyToken));
        }
        return cache.readThrough(eventKey(eventId),
                floor -> toJson(getEvent(eventId, floor)));
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not serialize read model", e);
        }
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
        Jdbi tenantDb = tenants.forEvent(eventId);
        if (tenantDb != null) {
            // an extracted tenant's database is singular: always current, so the
            // replica/RYW/floor semantics simply don't apply — any token is
            // trivially satisfied by reading it
            return tenantDb.withHandle(handle -> assembleDetail(handle, eventId));
        }
        return reads.read(consistencyToken, handle -> assembleDetail(handle, eventId));
    }

    private EventDetail assembleDetail(Handle handle, long eventId) {
        Event event = events.findById(handle, eventId)
                .orElseThrow(() -> new NotFoundException("event " + eventId + " not found"));
        return new EventDetail(
                event.id(), event.organizerId(), event.name(), event.venueName(),
                event.startsAt(), event.status(),
                events.sectionSummaries(handle, eventId),
                events.tiersForEvent(handle, eventId));
    }

    public EventAvailability getAvailability(long eventId, String consistencyToken) {
        Jdbi tenantDb = tenants.forEvent(eventId);
        if (tenantDb != null) {
            return tenantDb.withHandle(handle -> assembleAvailability(handle, eventId));
        }
        return reads.read(consistencyToken, handle -> assembleAvailability(handle, eventId));
    }

    private EventAvailability assembleAvailability(Handle handle, long eventId) {
        events.findById(handle, eventId)
                .orElseThrow(() -> new NotFoundException("event " + eventId + " not found"));
        return assemble(eventId,
                sections.sectionsForEvent(handle, eventId),
                sections.standingSoldForEvent(handle, eventId),
                sections.standingHeldForEvent(handle, eventId),
                seats.availabilityRows(handle, eventId));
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
