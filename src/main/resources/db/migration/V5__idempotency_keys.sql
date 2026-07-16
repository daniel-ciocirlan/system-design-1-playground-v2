-- Idempotency keys: one row per booking INTENT. The key is claimed inside the
-- booking's claim transaction (first statement), so "exactly one execution per key"
-- rides on the same unique-index mechanics that guarantee "one seat, one owner".
--
-- Lifecycle:
--   claimed (status_code null)  the intent is executing; concurrent duplicates wait
--   completed (201 + body)      the stored response is replayed verbatim to retries
--   released (row deleted)      the attempt terminally failed with no money moved
--                               (payment declined, claim rolled back) — the key is
--                               free again, a retry is a fresh attempt
--
-- response_body is TEXT, not jsonb, on purpose: replays must be byte-identical to
-- the original response, and jsonb normalizes key order and whitespace on write.

create table idempotency_keys (
    key           text primary key,
    customer_id   bigint not null references customers (id),
    request_hash  text not null,
    status_code   integer,
    response_body text,
    booking_id    bigint references bookings (id),
    created_at    timestamptz not null default now()
);
