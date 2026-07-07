-- Sections come in two kinds: SEATED (rows -> seats, as before) and STANDING
-- (no seats; a capacity sold as individual standing tickets, e.g. "Golden Circle").

alter table sections
    add column kind text not null default 'SEATED' check (kind in ('SEATED', 'STANDING'));

-- Both are meaningful only for STANDING sections; the check below enforces the pairing.
-- Standing sections price at section level (one tier for the whole area), seated
-- sections keep pricing per seat.
alter table sections
    add column standing_capacity integer check (standing_capacity > 0);
alter table sections
    add column pricing_tier_id bigint references pricing_tiers (id);

alter table sections
    add constraint chk_sections_kind_shape check (
        (kind = 'SEATED' and standing_capacity is null and pricing_tier_id is null)
        or
        (kind = 'STANDING' and standing_capacity is not null and pricing_tier_id is not null)
    );

-- One row per standing ticket sold (each ticket is an individual thing — scannable at
-- the door). Sold count for a section = count(*) here.
create table standing_tickets (
    id                bigint generated always as identity primary key,
    booking_id        bigint not null references bookings (id),
    section_id        bigint not null references sections (id),
    -- price at time of sale, mirroring booking_seats
    price_minor_units integer not null check (price_minor_units >= 0)
);

create index idx_standing_tickets_section on standing_tickets (section_id);
create index idx_standing_tickets_booking on standing_tickets (booking_id);

-- DELIBERATELY no database-level capacity guard (no trigger, no constraint on the
-- count): S0's booking does a naive count-then-insert, so concurrent bookings can
-- oversell a standing section — the same check-then-write race as seats. A later
-- station makes this fail visibly and fixes it. Do not "correct" it in S0.
