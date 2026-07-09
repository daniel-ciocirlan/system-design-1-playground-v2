-- pgbench: each client updates ONE seat inside event 1's availability DOCUMENT.
-- One row = one lock = every seller serializes behind every other seller, and each
-- write rewrites the whole multi-KB tuple (MVCC). The jsonb_set below stands in for
-- a real seat flip — the locking and tuple-rewrite costs are identical.
update availability_docs
set doc = jsonb_set(doc, '{lastSale}', to_jsonb(now()::text))
where event_id = 1;
