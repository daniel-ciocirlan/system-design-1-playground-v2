#!/usr/bin/env bash
# MEGACORP — the tenant whose success is everyone else's incident. Creates (or
# reuses) the MEGACORP organizer, gives it a fresh sold-from-zero hot event on
# the biggest venue, and points the demo partner token at it (a partner acts
# for a tenant — V13). Idempotent: re-running retires the previous drop.
#
#   ./labs/s11/make_tenant.sh      # prints: MEGACORP org=<id> event=<id>
set -euo pipefail
cd "$(dirname "$0")/../.."

PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

"${PSQL[@]}" <<'SQL' >/dev/null
begin;
insert into organizers (name)
select 'MEGACORP' where not exists (select 1 from organizers where name = 'MEGACORP');

-- retire any previous MEGACORP drop by RENAME, not delete (FK-referenced history)
update events set name = 'MEGACORP ARENA DROP (spent #' || id || ')', status = 'COMPLETED'
where name = 'MEGACORP ARENA DROP';

with org as (
    select id from organizers where name = 'MEGACORP'
), venue as (
    select v.id from venues v
    join venue_sections vs on vs.venue_id = v.id
    join venue_rows vr on vr.venue_section_id = vs.id
    join venue_seats s on s.venue_row_id = vr.id
    group by v.id order by count(s.id) desc limit 1
), ev as (
    insert into events (organizer_id, venue_id, name, starts_at, status)
    select org.id, venue.id, 'MEGACORP ARENA DROP', now() + interval '7 days', 'ON_SALE'
    from org, venue
    returning id, venue_id
), tier as (
    -- the tenant's OWN tier: borrowing another event's tier is a cross-tenant
    -- reference the schema permits and an extraction audit rejects
    insert into pricing_tiers (event_id, name, price_minor_units)
    select ev.id, 'MEGACORP GA', 18000 from ev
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

-- the demo partner acts for MEGACORP from here on
update partners set organizer_id = (select id from organizers where name = 'MEGACORP')
where status = 'ACTIVE';
commit;
SQL

ORG=$("${PSQL[@]}" -c "select id from organizers where name = 'MEGACORP'")
EV=$("${PSQL[@]}" -c "select id from events where name = 'MEGACORP ARENA DROP'")
SEATS=$("${PSQL[@]}" -c "select count(*) from seats where event_id = $EV")
# out-of-band write, out-of-band invalidation (the S10 rule)
docker compose exec -T redis redis-cli del "avail:$EV" "event:$EV" >/dev/null 2>&1 || true
echo "MEGACORP org=$ORG event=$EV ($SEATS seats + 800 standing, on sale)"
