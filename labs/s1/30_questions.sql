-- The three question cards against the three shapes. Run with \timing on.
-- Pick a real seat id first:
--   select id from seats where event_id = 1 and status = 'AVAILABLE' limit 1;

-- ============ Q1: "is seat :seat free?" =========================================

-- Shape A (normalized): one index descent. This is what the booking path does.
select status from seats where id = 14;

-- Shape B (document): the WHOLE document is detoasted to answer one byte.
-- (pg_column_size the doc first — that's your read amplification denominator.)
select jsonb_path_query(doc, '$.sections[*].rows[*].seats[*] ? (@.id == 14)')
from availability_docs where event_id = 1;

-- Shape C (counts): cannot be asked. Seat identity was aggregated away.

-- ============ Q2: "give me the whole seat map" ==================================

-- Shape A: the production availability join (~hundreds of rows, assembled in the app).
explain analyze
select sec.id, vsec.name, vr.id, vr.label, s.id, vseat.seat_number, s.status
from seats s
join venue_seats vseat on vseat.id = s.venue_seat_id
join venue_rows vr on vr.id = vseat.venue_row_id
join venue_sections vsec on vsec.id = vr.venue_section_id
join sections sec on sec.event_id = s.event_id and sec.venue_section_id = vsec.id
where s.event_id = 1
order by sec.id, vr.id, vseat.seat_number;

-- Shape B: one row, pre-shaped. No joins, no assembly.
explain analyze
select doc from availability_docs where event_id = 1;

-- ============ Q3: "how many left per section?" ==================================

-- Shape A: scan + aggregate every seat of the event.
explain analyze
select sec.id, count(s.id) filter (where s.status = 'AVAILABLE') as available
from sections sec
join venue_sections vsec on vsec.id = sec.venue_section_id
left join venue_rows vr on vr.venue_section_id = vsec.id
left join venue_seats vseat on vseat.venue_row_id = vr.id
left join seats s on s.venue_seat_id = vseat.id and s.event_id = sec.event_id
where sec.event_id = 1
group by sec.id;

-- Shape C: a handful of point reads.
explain analyze
select section_id, available from section_counts where event_id = 1;
