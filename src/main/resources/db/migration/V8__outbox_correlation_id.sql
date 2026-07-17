-- The trace thread crosses the async boundary: the outbox row remembers which
-- request created it, so the worker's log lines (and the webhook itself) can
-- carry the same correlation id the customer's request carried. One grep now
-- follows request -> settle txn -> outbox -> delivery attempt -> partner.
--
-- Nullable: rows born before this migration, and system-initiated work, may
-- have no originating request (the sweeper stamps its own sweep-scoped id).
alter table outbox add column correlation_id text;
