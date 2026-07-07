package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.Event;
import com.rockthecode.ticketing.domain.EventDetail;
import com.rockthecode.ticketing.domain.EventStatus;
import com.rockthecode.ticketing.domain.PricingTier;
import com.rockthecode.ticketing.domain.SectionKind;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.mapper.RowMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * SQL only. Every method executes against the {@link Handle} it is given —
 * repositories never open transactions; that is the service layer's job.
 */
public final class EventRepository {

    // why: mappers are written by hand so the column -> record wiring is visible,
    // not inferred by reflection.
    static final RowMapper<Event> EVENT_MAPPER = (rs, ctx) -> new Event(
            rs.getLong("id"),
            rs.getLong("organizer_id"),
            rs.getString("name"),
            rs.getString("venue_name"),
            rs.getObject("starts_at", OffsetDateTime.class).toInstant(),
            EventStatus.valueOf(rs.getString("status")));

    private static final RowMapper<PricingTier> TIER_MAPPER = (rs, ctx) -> new PricingTier(
            rs.getLong("id"),
            rs.getLong("event_id"),
            rs.getString("name"),
            rs.getInt("price_minor_units"));

    private static final String EVENT_COLUMNS = "id, organizer_id, name, venue_name, starts_at, status";

    public List<Event> list(Handle handle, int limit, int offset) {
        return handle.createQuery(
                        "select " + EVENT_COLUMNS + " from events order by starts_at, id limit :limit offset :offset")
                .bind("limit", limit)
                .bind("offset", offset)
                .map(EVENT_MAPPER)
                .list();
    }

    public Optional<Event> findById(Handle handle, long id) {
        return handle.createQuery("select " + EVENT_COLUMNS + " from events where id = :id")
                .bind("id", id)
                .map(EVENT_MAPPER)
                .findOne();
    }

    public List<Event> listByOrganizer(Handle handle, long organizerId) {
        return handle.createQuery(
                        "select " + EVENT_COLUMNS + " from events where organizer_id = :organizerId order by starts_at, id")
                .bind("organizerId", organizerId)
                .map(EVENT_MAPPER)
                .list();
    }

    public List<EventDetail.SectionSummary> sectionSummaries(Handle handle, long eventId) {
        return handle.createQuery("""
                        select sec.id, sec.name, sec.kind, sec.standing_capacity,
                               count(distinct r.id) as row_count,
                               count(s.id) as seat_count
                        from sections sec
                        left join seat_rows r on r.section_id = sec.id
                        left join seats s on s.row_id = r.id
                        where sec.event_id = :eventId
                        group by sec.id, sec.name, sec.kind, sec.standing_capacity
                        order by sec.id
                        """)
                .bind("eventId", eventId)
                .map((rs, ctx) -> new EventDetail.SectionSummary(
                        rs.getLong("id"),
                        rs.getString("name"),
                        SectionKind.valueOf(rs.getString("kind")),
                        rs.getInt("row_count"),
                        rs.getInt("seat_count"),
                        rs.getObject("standing_capacity", Integer.class)))
                .list();
    }

    public List<PricingTier> tiersForEvent(Handle handle, long eventId) {
        return handle.createQuery(
                        "select id, event_id, name, price_minor_units from pricing_tiers where event_id = :eventId order by price_minor_units desc, id")
                .bind("eventId", eventId)
                .map(TIER_MAPPER)
                .list();
    }
}
