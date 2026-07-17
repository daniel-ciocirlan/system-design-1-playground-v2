-- CONTRACT (step 3 of the parallel change): the old shape is removed and the new
-- one becomes law. Deployed ONLY after (a) the backfill reports zero unmigrated
-- rows and (b) every running reader is on first_name/last_name — after this
-- commits, rolling BACK to old code is impossible. The contract is the point of
-- no return; that is why it ships last, alone.
--
-- The guard UPDATE makes this migration safe even if a straggler row appeared
-- between the backfill and this deploy (idempotent, usually 0 rows).
update customers
set first_name = split_part(full_name, ' ', 1),
    last_name  = coalesce(nullif(substr(full_name, length(split_part(full_name, ' ', 1)) + 2), ''),
                          split_part(full_name, ' ', 1))
where first_name is null;

-- NOTE (the production door, argued in stations/s7.md): SET NOT NULL scans the
-- table under ACCESS EXCLUSIVE. At our 1M rows that is a measured sub-second
-- pause; at 100M you would ADD CONSTRAINT ... CHECK (first_name IS NOT NULL)
-- NOT VALID, VALIDATE it in a separate transaction (no read-blocking lock), and
-- only then SET NOT NULL — PostgreSQL 12+ skips the scan when a valid CHECK
-- already proves the claim.
alter table customers alter column first_name set not null;
alter table customers alter column last_name set not null;
alter table customers drop column full_name;
