-- Shape C: pre-aggregated counts — one row per (event, section) with the number of
-- available seats. This is the "wide-column / dashboard" shape: Q3 becomes a point
-- read; Q1 becomes UNANSWERABLE (seat identity was projected away).
--
-- The question this lab deliberately leaves open: WHO updates these rows when a
-- seat sells, and inside which transaction?

drop table if exists section_counts;

create table section_counts (
    section_id bigint primary key references sections (id),
    event_id   bigint not null references events (id),
    available  integer not null
);

insert into section_counts (section_id, event_id, available)
select sec.id, sec.event_id,
       count(s.id) filter (where s.status = 'AVAILABLE')
from sections sec
join venue_sections vsec on vsec.id = sec.venue_section_id
left join venue_rows vr on vr.venue_section_id = vsec.id
left join venue_seats vseat on vseat.venue_row_id = vr.id
left join seats s on s.venue_seat_id = vseat.id and s.event_id = sec.event_id
where vsec.kind = 'SEATED'
group by sec.id, sec.event_id;

create index idx_section_counts_event on section_counts (event_id);
