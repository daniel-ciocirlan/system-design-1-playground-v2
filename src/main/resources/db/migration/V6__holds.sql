-- Holds: a customer's exclusive claim on inventory, with a deadline. What S0's
-- checkout did by accident (a PENDING booking pinning seats) becomes a first-class
-- fact with an owner, a TTL, and a lifecycle:
--
--   ACTIVE     owns its inventory (seats are HELD, standing counts against capacity)
--   CONFIRMED  the hold became a booking — ownership transferred, atomically
--   RELEASED   the customer let go early
--   EXPIRED    the sweeper collected it after expires_at
--
-- Line rows (hold_seats / hold_standing) exist only while the hold is ACTIVE —
-- they are deleted when the hold leaves that state, so the unique index on
-- hold_seats.seat_id is the same one-owner guarantee booking_seats got at S2.
-- booking_id is set the moment a confirm starts charging: a hold with a booking_id
-- is mid-payment and must NOT be swept until the outcome is known.

create table holds (
    id          bigint generated always as identity primary key,
    event_id    bigint not null references events (id),
    customer_id bigint not null references customers (id),
    status      text not null default 'ACTIVE'
                check (status in ('ACTIVE', 'CONFIRMED', 'RELEASED', 'EXPIRED')),
    expires_at  timestamptz not null,
    booking_id  bigint references bookings (id),
    created_at  timestamptz not null default now()
);

create index idx_holds_expiry on holds (expires_at) where status = 'ACTIVE';

create table hold_seats (
    hold_id bigint not null references holds (id),
    seat_id bigint not null references seats (id)
);

create unique index uq_hold_seats_seat on hold_seats (seat_id);
create index idx_hold_seats_hold on hold_seats (hold_id);

create table hold_standing (
    hold_id           bigint not null references holds (id),
    section_id        bigint not null references sections (id),
    quantity          integer not null check (quantity > 0),
    -- the price promised when the hold was taken — confirm charges THIS, not
    -- whatever the tier says later
    price_minor_units integer not null check (price_minor_units >= 0)
);

create index idx_hold_standing_hold on hold_standing (hold_id);
create index idx_hold_standing_section on hold_standing (section_id);

-- seats gain a third state: HELD sits between AVAILABLE and SOLD
alter table seats drop constraint seats_status_check;
alter table seats add constraint seats_status_check
    check (status in ('AVAILABLE', 'HELD', 'SOLD'));
