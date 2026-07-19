#!/usr/bin/env bash
# THE DROP — one brand-new event, every seat AVAILABLE, standing wide open,
# instantiated from the biggest venue's template. This is the event everyone
# arrives for at 10:00. Idempotent: re-running replaces the previous drop.
#
#   ./labs/s8/drop_event.sh        # prints the event id (k6/onsale.js finds it by name)
set -euo pipefail
cd "$(dirname "$0")/../.."

PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

"${PSQL[@]}" <<'SQL' >/dev/null
begin;
-- retire any previous drop by RENAME, not delete: its seats may be referenced by
-- real bookings (FK), and sold history is data, not garbage. k6 targets by name,
-- so the fresh drop is always the only 'THE DROP'.
update events set name = 'THE DROP (spent #' || id || ')', status = 'COMPLETED'
where name = 'THE DROP';

with venue as (
    -- the biggest house we have
    select v.id from venues v
    join venue_sections vs on vs.venue_id = v.id
    join venue_rows vr on vr.venue_section_id = vs.id
    join venue_seats s on s.venue_row_id = vr.id
    group by v.id order by count(s.id) desc limit 1
), ev as (
    insert into events (organizer_id, venue_id, name, starts_at, status)
    select (select id from organizers order by id limit 1),
           venue.id, 'THE DROP', now() + interval '7 days', 'ON_SALE'
    from venue
    returning id, venue_id
), tier as (
    -- the drop's OWN tier: a borrowed catalog tier is a cross-event reference
    -- that the event detail never publishes (its pricingTiers list is
    -- event-owned) — a strict consumer pricing the seats from the detail
    -- would find a tier id it has never been told about
    insert into pricing_tiers (event_id, name, price_minor_units)
    select ev.id, 'DROP GA', 25600 from ev
    returning id
), secs as (
    insert into sections (event_id, venue_section_id, standing_capacity, pricing_tier_id)
    select ev.id, vs.id,
           case when vs.kind = 'STANDING' then 800 end,
           case when vs.kind = 'STANDING' then (select id from tier) end
    from ev join venue_sections vs on vs.venue_id = ev.venue_id
    returning id
)
insert into seats (event_id, venue_seat_id, pricing_tier_id, status)
select ev.id, s.id, (select id from tier), 'AVAILABLE'
from ev
join venue_sections vs on vs.venue_id = ev.venue_id and vs.kind = 'SEATED'
join venue_rows vr on vr.venue_section_id = vs.id
join venue_seats s on s.venue_row_id = vr.id;
commit;
SQL

ID=$("${PSQL[@]}" -c "select id from events where name = 'THE DROP'")
SEATS=$("${PSQL[@]}" -c "select count(*) from seats where event_id = $ID")
STANDING=$("${PSQL[@]}" -c "select coalesce(sum(standing_capacity),0) from sections where event_id = $ID")
echo "THE DROP: event $ID — $SEATS seats + $STANDING standing, all on sale"

# S10: this script writes AROUND the app (raw SQL), so it must invalidate
# around the app too — out-of-band writes need out-of-band invalidation, or
# the cache keeps serving the world that existed before this script ran.
docker compose exec -T redis redis-cli del "avail:$ID" "event:$ID" >/dev/null 2>&1 || true
