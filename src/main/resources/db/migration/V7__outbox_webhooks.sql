-- The transactional outbox: "tell the partner" becomes a ROW, written in the same
-- transaction as the fact it announces. The booking and its announcement commit or
-- roll back together; delivery is a separate concern with its own clock, retries,
-- and failure budget. One row per (event x destination webhook) — delivery state
-- is per-destination.
--
-- payload is TEXT (same reasoning as idempotency_keys.response_body): the bytes we
-- sign and send are exactly the bytes we stored.

create table partner_webhooks (
    id         bigint generated always as identity primary key,
    partner_id bigint not null references partners (id),
    url        text not null,
    secret     text not null,
    created_at timestamptz not null default now()
);

create table outbox (
    id              bigint generated always as identity primary key,
    event_type      text not null,
    payload         text not null,
    webhook_id      bigint not null references partner_webhooks (id),
    status          text not null default 'PENDING'
                    check (status in ('PENDING', 'DELIVERED', 'DEAD')),
    attempts        integer not null default 0,
    next_attempt_at timestamptz not null default now(),
    created_at      timestamptz not null default now()
);

-- the worker's whole working set: due, undelivered rows
create index idx_outbox_due on outbox (next_attempt_at) where status = 'PENDING';
