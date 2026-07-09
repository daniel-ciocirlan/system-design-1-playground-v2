-- Shape B: the whole seat map as ONE JSONB document per event.
-- This is what a document store (or a denormalized read model) would hold.
-- Rebuild at will: drop + recreate is idempotent.

drop table if exists availability_docs;

create table availability_docs (
    event_id bigint primary key references events (id),
    doc      jsonb not null
);

insert into availability_docs (event_id, doc)
select e.id,
       jsonb_build_object(
           'eventId', e.id,
           'sections', coalesce((
               select jsonb_agg(jsonb_build_object(
                          'id', sec.id,
                          'name', vsec.name,
                          'kind', vsec.kind,
                          'rows', coalesce((
                              select jsonb_agg(jsonb_build_object(
                                         'id', vr.id,
                                         'label', vr.label,
                                         'seats', (
                                             select jsonb_agg(jsonb_build_object(
                                                        'id', s.id,
                                                        'number', vseat.seat_number,
                                                        'status', s.status)
                                                    order by vseat.seat_number)
                                             from seats s
                                             join venue_seats vseat on vseat.id = s.venue_seat_id
                                             where s.event_id = e.id
                                               and vseat.venue_row_id = vr.id))
                                     order by vr.id)
                              from venue_rows vr
                              where vr.venue_section_id = vsec.id), '[]'::jsonb))
                      order by sec.id)
               from sections sec
               join venue_sections vsec on vsec.id = sec.venue_section_id
               where sec.event_id = e.id), '[]'::jsonb))
from events e;

-- how big is one aggregate?
select event_id, pg_column_size(doc) as doc_bytes
from availability_docs order by doc_bytes desc limit 5;
