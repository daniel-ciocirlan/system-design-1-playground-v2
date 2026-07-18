-- S11: partners belong to tenants. The organizer IS the tenant boundary of this
-- business (their events, their inventory, their money), and a partner token
-- acts on behalf of exactly one of them. Nullable on purpose: a platform-wide
-- partner (reporting, aggregation) is a real thing — attribution then falls
-- back to the event being touched, which is the primary tenant signal anyway.
alter table partners
    add column organizer_id bigint references organizers (id);

comment on column partners.organizer_id is
    'the tenant this token acts for; null = platform-wide partner';
