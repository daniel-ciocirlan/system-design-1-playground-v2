-- Partners: machine consumers of the API with static bearer tokens.
--
-- token_hash is SHA-256 of the token, not PBKDF2 like customer passwords: passwords
-- are low-entropy human secrets that need a deliberately slow hash; API tokens are
-- 256-bit random strings, so a fast hash both suffices and keeps per-request auth
-- cheap. The plaintext token is shown once at creation and never stored.
--
-- Each partner acts through a service-account customer (customer_id): bookings
-- always belong to a customer, so the partner IS a customer of record — one auth
-- model for humans (sessions), one for machines (tokens), one ownership model.

create table partners (
    id          bigint generated always as identity primary key,
    name        text not null unique,
    token_hash  text not null unique,
    status      text not null default 'ACTIVE' check (status in ('ACTIVE', 'DISABLED')),
    customer_id bigint not null references customers (id),
    created_at  timestamptz not null default now()
);
