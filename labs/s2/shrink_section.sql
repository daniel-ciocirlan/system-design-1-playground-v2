-- Stage the write-skew demo: shrink one standing section of an ON_SALE event so
-- only 3 tickets remain. (Seeded sections have hundreds free — the race needs a
-- nearly-full one.) Prints the section + event to attack with burst.sh.

with target as (
    select sec.id, sec.event_id,
           (select count(*) from standing_tickets st where st.section_id = sec.id) as sold
    from sections sec
    join events e on e.id = sec.event_id
    where sec.standing_capacity is not null
      and e.status = 'ON_SALE'
    order by sec.id
    limit 1
)
update sections
set standing_capacity = target.sold + 3
from target
where sections.id = target.id
returning sections.id as section_id, sections.event_id,
          target.sold as tickets_sold, sections.standing_capacity as new_capacity;
