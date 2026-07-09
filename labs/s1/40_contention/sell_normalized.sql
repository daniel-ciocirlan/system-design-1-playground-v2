-- pgbench: each client sells a RANDOM seat of event 1 (normalized rows).
-- Different rows => row locks rarely collide => sellers don't wait on each other.
-- Adjust the id range to your seeded catalog:
--   select min(id), max(id) from seats where event_id = 1;
\set sid random(1, 500)
update seats set status = 'SOLD' where id = :sid and event_id = 1;
