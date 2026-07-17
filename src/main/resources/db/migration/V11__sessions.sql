-- Sessions move out of process memory and into the database — the app tier
-- becomes stateless. Two bugs die at once: a restart no longer logs everyone out
-- (the session outlives the process), and ANY replica can serve ANY customer
-- (the session outlives the routing decision). Sticky sessions stop being
-- load-bearing the moment this table exists.
--
-- token_hash, not the token (same rule as partners.token_hash since S4): the
-- stored value must be useless to whoever reads a backup.
create table sessions (
    token_hash  text primary key,
    customer_id bigint not null references customers (id),
    created_at  timestamptz not null default now(),
    expires_at  timestamptz not null
);

-- the sweeper's cleanup scan
create index idx_sessions_expiry on sessions (expires_at);
