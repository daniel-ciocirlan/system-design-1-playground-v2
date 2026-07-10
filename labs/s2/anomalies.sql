-- S2 anomaly detectors. A healthy catalog returns zero rows from both.

-- 1) DOUBLE-SOLD SEATS: one chair, multiple confirmed bookings — and because
--    checkout charges before confirming, every row here is also a customer CHARGED
--    for a seat somebody else may sit in.
select bs.seat_id,
       count(*)                              as sold_times,
       array_agg(b.id order by b.id)         as booking_ids,
       array_agg(c.email order by b.id)      as charged_customers,
       sum(p.amount_minor_units)             as total_charged_minor_units
from booking_seats bs
join bookings b  on b.id = bs.booking_id
join customers c on c.id = b.customer_id
left join payments p on p.booking_id = b.id and p.status = 'SUCCEEDED'
group by bs.seat_id
having count(*) > 1
order by sold_times desc;

-- 2) OVERSOLD STANDING SECTIONS: more tickets than capacity. The availability API
--    clamps remaining at 0, so this is INVISIBLE on the storefront — only the data
--    tells the truth.
select sec.id                                as section_id,
       sec.event_id,
       vsec.name,
       sec.standing_capacity,
       count(st.id)                          as tickets_sold,
       count(st.id) - sec.standing_capacity  as oversold_by
from sections sec
join venue_sections vsec on vsec.id = sec.venue_section_id
join standing_tickets st on st.section_id = sec.id
where sec.standing_capacity is not null
group by sec.id, sec.event_id, vsec.name, sec.standing_capacity
having count(st.id) > sec.standing_capacity
order by oversold_by desc;
