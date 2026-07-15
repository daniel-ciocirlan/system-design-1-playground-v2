-- S2: close the last-seat races with the minimum mechanism per anomaly.
--
-- Anomaly 1 (seat double-sell) is closed by a CONSTRAINT, not a lock and not an
-- isolation level: a seat can appear in booking_seats at most once, enforced by the
-- database at any isolation. The racing transaction that loses gets a unique
-- violation inside its claim — before any money moves — and the service maps it to
-- a clean 409.
--
-- Anomaly 2 (standing oversell / write skew) cannot be expressed as a row constraint
-- (it is a COUNT versus a capacity); it is closed in code by locking the section row
-- (select ... for update) before counting. See SectionRepository.findByIdsForUpdate.

-- Repair first: a catalog that ran the S2 break demo contains real double-sells.
-- Keep the earliest sale per seat; orphaned later bookings stay as FAILED-looking
-- evidence of the bug era (dev-stage cleanup — production would owe refunds here).
delete from booking_seats bs
using booking_seats earlier
where bs.seat_id = earlier.seat_id
  and bs.booking_id > earlier.booking_id;

drop index idx_booking_seats_seat;
create unique index uq_booking_seats_seat on booking_seats (seat_id);
