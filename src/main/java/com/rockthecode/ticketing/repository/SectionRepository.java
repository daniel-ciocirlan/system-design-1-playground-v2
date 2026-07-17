package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.SectionKind;
import org.jdbi.v3.core.Handle;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** SQL only; executes against the handle it is given. */
public final class SectionRepository {

    /**
     * A section with everything the availability and booking paths need.
     * {@code standingCapacity} and {@code priceMinorUnits} are null for SEATED sections
     * (seated pricing lives on the seats).
     */
    public record SectionInfo(
            long id,
            long eventId,
            String name,
            SectionKind kind,
            Integer standingCapacity,
            Integer priceMinorUnits
    ) {}

    private static final String SELECT_INFO = """
            select sec.id, sec.event_id, vsec.name, vsec.kind, sec.standing_capacity,
                   t.price_minor_units
            from sections sec
            join venue_sections vsec on vsec.id = sec.venue_section_id
            left join pricing_tiers t on t.id = sec.pricing_tier_id
            """;

    public List<SectionInfo> sectionsForEvent(Handle handle, long eventId) {
        return handle.createQuery(SELECT_INFO + " where sec.event_id = :eventId order by sec.id")
                .bind("eventId", eventId)
                .map(SectionRepository::mapInfo)
                .list();
    }

    public List<SectionInfo> findByIds(Handle handle, List<Long> sectionIds) {
        return handle.createQuery(SELECT_INFO + " where sec.id in (<sectionIds>) order by sec.id")
                .bindList("sectionIds", sectionIds)
                .map(SectionRepository::mapInfo)
                .list();
    }

    /**
     * Like findByIds, but takes a row lock on each section (the booking claim path).
     * why: "sold count <= capacity" is a COUNT-vs-capacity rule — no row constraint
     * can express it, so concurrent claims for the same section must serialize.
     * Locking in sec.id order (order by + for update) makes multi-section claims
     * acquire locks in a consistent order, which prevents deadlocks between them.
     */
    public List<SectionInfo> findByIdsForUpdate(Handle handle, List<Long> sectionIds) {
        return handle.createQuery(SELECT_INFO + " where sec.id in (<sectionIds>) order by sec.id for update of sec")
                .bindList("sectionIds", sectionIds)
                .map(SectionRepository::mapInfo)
                .list();
    }

    /** Standing tickets sold so far in one section. The booking path's availability check. */
    public int countStandingSold(Handle handle, long sectionId) {
        return handle.createQuery("select count(*) from standing_tickets where section_id = :sectionId")
                .bind("sectionId", sectionId)
                .mapTo(Integer.class)
                .one();
    }

    /** Standing capacity claimed by LIVE holds in one section (expired-but-unswept holds don't count). */
    public int countStandingHeld(Handle handle, long sectionId) {
        return handle.createQuery("""
                        select coalesce(sum(hs.quantity), 0)
                        from hold_standing hs
                        join holds h on h.id = hs.hold_id
                        where hs.section_id = :sectionId
                          and h.status = 'ACTIVE' and h.expires_at > now()
                        """)
                .bind("sectionId", sectionId)
                .mapTo(Integer.class)
                .one();
    }

    /** Standing capacity held per section across an event, live holds only. */
    public Map<Long, Integer> standingHeldForEvent(Handle handle, long eventId) {
        Map<Long, Integer> held = new HashMap<>();
        handle.createQuery("""
                        select hs.section_id, sum(hs.quantity) as held_count
                        from hold_standing hs
                        join holds h on h.id = hs.hold_id
                        where h.event_id = :eventId
                          and h.status = 'ACTIVE' and h.expires_at > now()
                        group by hs.section_id
                        """)
                .bind("eventId", eventId)
                .map((rs, ctx) -> Map.entry(rs.getLong("section_id"), rs.getInt("held_count")))
                .forEach(entry -> held.put(entry.getKey(), entry.getValue()));
        return held;
    }

    /** Standing tickets sold per section across an event; sections with zero sales are absent. */
    public Map<Long, Integer> standingSoldForEvent(Handle handle, long eventId) {
        Map<Long, Integer> sold = new HashMap<>();
        handle.createQuery("""
                        select st.section_id, count(*) as sold_count
                        from standing_tickets st
                        join sections sec on sec.id = st.section_id
                        where sec.event_id = :eventId
                        group by st.section_id
                        """)
                .bind("eventId", eventId)
                .map((rs, ctx) -> Map.entry(rs.getLong("section_id"), rs.getInt("sold_count")))
                .forEach(entry -> sold.put(entry.getKey(), entry.getValue()));
        return sold;
    }

    private static SectionInfo mapInfo(java.sql.ResultSet rs, org.jdbi.v3.core.statement.StatementContext ctx)
            throws java.sql.SQLException {
        return new SectionInfo(
                rs.getLong("id"),
                rs.getLong("event_id"),
                rs.getString("name"),
                SectionKind.valueOf(rs.getString("kind")),
                rs.getObject("standing_capacity", Integer.class),
                rs.getObject("price_minor_units", Integer.class));
    }
}
