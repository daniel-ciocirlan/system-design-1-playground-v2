package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.Event;
import com.rockthecode.ticketing.domain.EventDetail;
import com.rockthecode.ticketing.domain.EventStatus;
import com.rockthecode.ticketing.domain.PricingTier;
import com.rockthecode.ticketing.domain.SectionKind;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.mapper.RowMapper;

import java.time.Instant;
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

    // the venue name lives on the venue entity; every event read joins it in
    private static final String EVENT_SELECT = """
            select e.id, e.organizer_id, e.name, v.name as venue_name, e.starts_at, e.status
            from events e
            join venues v on v.id = e.venue_id
            """;

    /**
     * Keyset page: rows strictly after the (starts_at, id) position, in that order.
     * Null position means "from the top". The composite row-value comparison is the
     * whole trick: the page is defined by a VALUE in the ordering, not a row count,
     * so concurrent inserts and deletes cannot shift it.
     */
    public List<Event> listPage(Handle handle, Instant afterStartsAt, Long afterId, int count) {
        String where = afterStartsAt == null
                ? ""
                : " where (e.starts_at, e.id) > (:afterStartsAt, :afterId)";
        var query = handle.createQuery(
                        EVENT_SELECT + where + " order by e.starts_at, e.id limit :count")
                .bind("count", count);
        if (afterStartsAt != null) {
            query.bind("afterStartsAt", afterStartsAt).bind("afterId", afterId);
        }
        return query.map(EVENT_MAPPER).list();
    }

    public Optional<Event> findById(Handle handle, long id) {
        return handle.createQuery(EVENT_SELECT + " where e.id = :id")
                .bind("id", id)
                .map(EVENT_MAPPER)
                .findOne();
    }

    public List<Event> listByOrganizer(Handle handle, long organizerId) {
        return handle.createQuery(
                        EVENT_SELECT + " where e.organizer_id = :organizerId order by e.starts_at, e.id")
                .bind("organizerId", organizerId)
                .map(EVENT_MAPPER)
                .list();
    }

    public List<EventDetail.SectionSummary> sectionSummaries(Handle handle, long eventId) {
        return handle.createQuery("""
                        select sec.id, vsec.name, vsec.kind, sec.standing_capacity,
                               count(distinct vr.id) as row_count,
                               count(s.id) as seat_count
                        from sections sec
                        join venue_sections vsec on vsec.id = sec.venue_section_id
                        left join venue_rows vr on vr.venue_section_id = vsec.id
                        left join venue_seats vseat on vseat.venue_row_id = vr.id
                        left join seats s on s.venue_seat_id = vseat.id and s.event_id = sec.event_id
                        where sec.event_id = :eventId
                        group by sec.id, vsec.name, vsec.kind, sec.standing_capacity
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
