-- The S1 break: venue-as-a-string means geometry exists once per EVENT, free to
-- disagree. Run this against the s0-tag catalog (git checkout s0, reseed):
--   same venue name, different seat counts => the DB holds contradictions.
--
-- On the s1 schema this query is unwritable as-is (venue_name is gone) — geometry
-- exists once per venue and the contradiction is unrepresentable.

select venue_name,
       count(*)                          as events_at_venue,
       count(distinct total_seats)       as disagreeing_geometries,
       min(total_seats)                  as smallest_claim,
       max(total_seats)                  as largest_claim
from events e
join (select event_id, count(*) as total_seats from seats group by event_id) s
     on s.event_id = e.id
group by venue_name
having count(distinct total_seats) > 1
order by disagreeing_geometries desc;
