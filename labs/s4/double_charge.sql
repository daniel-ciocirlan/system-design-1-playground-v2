-- S4 evidence queries. Run after the retry break:
--   docker compose exec -T postgres psql -U ticketing -d ticketing -f - < labs/s4/double_charge.sql

-- 1) THE MONEY TRAIL for partner traffic: every booking made through a partner's
--    service account, with its charges. After the break you will see one INTENT
--    as two CONFIRMED bookings, each with its own SUCCEEDED charge.
select b.id as booking_id, pt.name as partner, b.status,
       b.total_minor_units, p.status as payment, b.created_at
from bookings b
join partners pt on pt.customer_id = b.customer_id
left join payments p on p.booking_id = b.id
order by b.id desc
limit 10;

-- 2) THE SMOKING GUN: pairs of bookings that are the same intent executed twice —
--    same customer, same event, same amount, created within 10 seconds, both
--    successfully charged. A healthy system returns zero rows.
select b1.id as first_booking, b2.id as second_booking,
       b1.customer_id, b1.event_id, b1.total_minor_units as charged_each,
       2 * b1.total_minor_units as customer_paid_total,
       b2.created_at - b1.created_at as gap
from bookings b1
join bookings b2
  on b2.customer_id = b1.customer_id
 and b2.event_id = b1.event_id
 and b2.total_minor_units = b1.total_minor_units
 and b2.id > b1.id
 and b2.created_at - b1.created_at between interval '0 seconds' and interval '10 seconds'
-- The recency window must be SHORTER than the gap between the break demo and the
-- fix demo, or the fix's "zero rows" is a lie: the break's pair is still in the
-- table (fixing forward does not un-take money) and would photobomb the proof.
-- 5 minutes: long enough to read the break's output, short enough that the pair
-- has aged out by the time the keyed run is measured. (S4 dry-run: the break was
-- 73 minutes before the fix demo, so the 1-hour window hid it by luck.)
where b1.created_at > now() - interval '5 minutes'
  and exists (select 1 from payments where booking_id = b1.id and status = 'SUCCEEDED')
  and exists (select 1 from payments where booking_id = b2.id and status = 'SUCCEEDED')
order by b1.id desc;

-- 3) THE UNHEARD CHARGE (registry #4): bookings stuck PENDING with NO payment row
--    on our side. If the gateway's log says SUCCEEDED for their reference, money
--    moved and only the gateway knows. (Fix: reconciliation — a later station.)
select b.id as booking_id, b.status, b.total_minor_units, b.created_at
from bookings b
where b.status = 'PENDING'
  and not exists (select 1 from payments where booking_id = b.id)
order by b.id desc
limit 10;
