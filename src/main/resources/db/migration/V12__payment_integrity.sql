-- Money invariants get constraints, not hopes (the S2 rule, applied to payments):
-- one booking can have at most ONE successful charge. The S8 gauntlet caught two
-- reconcilers (one per replica) both settling the same PENDING booking — the race
-- is fixed with a row lock in the reconciler, and this index makes any recurrence
-- IMPOSSIBLE rather than merely unlikely.
--
-- Dedupe guard first (same move as V3): if any booking already carries duplicate
-- SUCCEEDED rows, keep the earliest — it is the record of the one real charge.
delete from payments p
using payments keeper
where p.booking_id = keeper.booking_id
  and p.status = 'SUCCEEDED' and keeper.status = 'SUCCEEDED'
  and p.id > keeper.id;

create unique index uq_payments_booking_succeeded
    on payments (booking_id) where status = 'SUCCEEDED';
