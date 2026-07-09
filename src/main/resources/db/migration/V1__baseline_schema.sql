-- S0 baseline schema. Money is integer minor units (cents); timestamps are timestamptz.

create table organizers (
    id         bigint generated always as identity primary key,
    name       text not null,
    created_at timestamptz not null default now()
);

create table customers (
    id            bigint generated always as identity primary key,
    email         text not null unique,
    full_name     text not null,
    -- PBKDF2 (JDK-only, no bcrypt dependency): "pbkdf2$<iterations>$<b64 salt>$<b64 hash>"
    password_hash text not null,
    created_at    timestamptz not null default now()
);

create table events (
    id           bigint generated always as identity primary key,
    organizer_id bigint not null references organizers (id),
    name         text not null,
    venue_name   text not null,
    starts_at    timestamptz not null,
    status       text not null check (status in ('ON_SALE', 'CANCELLED', 'COMPLETED')),
    created_at   timestamptz not null default now()
);

create index idx_events_organizer on events (organizer_id);
create index idx_events_starts_at on events (starts_at);

create table pricing_tiers (
    id                bigint generated always as identity primary key,
    event_id          bigint not null references events (id),
    name              text not null,
    price_minor_units integer not null check (price_minor_units >= 0),
    unique (event_id, name)
);

create index idx_pricing_tiers_event on pricing_tiers (event_id);

-- A section is a named area of the venue with a kind: SEATED (rows of individually
-- sold seats, priced per seat) or STANDING (no seats; a capacity sold as standing
-- tickets, one price for the whole area — e.g. "Golden Circle").
create table sections (
    id                bigint generated always as identity primary key,
    event_id          bigint not null references events (id),
    name              text not null,
    kind              text not null default 'SEATED' check (kind in ('SEATED', 'STANDING')),
    standing_capacity integer check (standing_capacity > 0),
    pricing_tier_id   bigint references pricing_tiers (id),
    unique (event_id, name),
    -- each kind uses exactly its own columns; invalid shapes are unrepresentable
    constraint chk_sections_kind_shape check (
        (kind = 'SEATED' and standing_capacity is null and pricing_tier_id is null)
        or
        (kind = 'STANDING' and standing_capacity is not null and pricing_tier_id is not null)
    )
);

create index idx_sections_event on sections (event_id);

-- "rows" is a reserved word in SQL; seat_rows keeps queries quote-free.
create table seat_rows (
    id         bigint generated always as identity primary key,
    section_id bigint not null references sections (id),
    label      text not null,
    unique (section_id, label)
);

create index idx_seat_rows_section on seat_rows (section_id);

create table seats (
    id              bigint generated always as identity primary key,
    row_id          bigint not null references seat_rows (id),
    -- event_id is denormalized onto seats so availability and status queries hit one
    -- indexed table instead of a three-way join. The seed and booking paths keep it
    -- consistent with row -> section -> event.
    event_id        bigint not null references events (id),
    pricing_tier_id bigint not null references pricing_tiers (id),
    seat_number     integer not null check (seat_number > 0),
    status          text not null default 'AVAILABLE' check (status in ('AVAILABLE', 'SOLD')),
    unique (row_id, seat_number)
);

create index idx_seats_event_status on seats (event_id, status);
create index idx_seats_row on seats (row_id);
create index idx_seats_tier on seats (pricing_tier_id);

-- Checkout lifecycle: a booking is created PENDING while inventory is claimed, the
-- gateway is charged, then the booking settles CONFIRMED (paid) or FAILED (declined,
-- inventory released).
create table bookings (
    id                bigint generated always as identity primary key,
    event_id          bigint not null references events (id),
    customer_id       bigint not null references customers (id),
    status            text not null default 'PENDING' check (status in ('PENDING', 'CONFIRMED', 'FAILED')),
    total_minor_units bigint not null check (total_minor_units >= 0),
    created_at        timestamptz not null default now()
);

create index idx_bookings_event on bookings (event_id);
create index idx_bookings_customer on bookings (customer_id);
create index idx_bookings_status on bookings (status);

create table booking_seats (
    booking_id        bigint not null references bookings (id),
    seat_id           bigint not null references seats (id),
    -- price at time of sale, so later tier price changes don't rewrite history
    price_minor_units integer not null check (price_minor_units >= 0),
    primary key (booking_id, seat_id)
);

create index idx_booking_seats_seat on booking_seats (seat_id);

-- One row per standing ticket sold (each ticket is an individual thing — scannable at
-- the door). Sold count for a section = count(*) here.
create table standing_tickets (
    id                bigint generated always as identity primary key,
    booking_id        bigint not null references bookings (id),
    section_id        bigint not null references sections (id),
    price_minor_units integer not null check (price_minor_units >= 0)
);

create index idx_standing_tickets_section on standing_tickets (section_id);
create index idx_standing_tickets_booking on standing_tickets (booking_id);

-- One row per charge attempt against the gateway.
create table payments (
    id                 bigint generated always as identity primary key,
    booking_id         bigint not null references bookings (id),
    amount_minor_units bigint not null check (amount_minor_units >= 0),
    status             text not null check (status in ('SUCCEEDED', 'DECLINED')),
    gateway_payment_id text not null,
    created_at         timestamptz not null default now()
);

create index idx_payments_booking on payments (booking_id);
