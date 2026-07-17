-- EXPAND (step 1 of the parallel change): add the new shape NEXT TO the old one.
-- Nullable, no backfill, no constraints — this migration must be a no-op to every
-- running reader and writer, old or new, because it applies at the boot of the
-- FIRST new replica while the old replica is still serving.
--
-- Structure moves here; data moves in labs/s7/backfill.sh (online, batched);
-- the contract (NOT NULL + dropping full_name) waits until no code path needs
-- the old column — that is V10, deployed separately.
alter table customers
    add column first_name text,
    add column last_name  text;
