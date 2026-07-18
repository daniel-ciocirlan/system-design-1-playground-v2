package com.rockthecode.ticketing.seed;

import com.rockthecode.ticketing.App;
import com.rockthecode.ticketing.auth.Passwords;
import com.rockthecode.ticketing.auth.Tokens;
import com.rockthecode.ticketing.config.AppConfig;
import com.rockthecode.ticketing.repository.PartnerRepository;
import com.rockthecode.ticketing.repository.WebhookRepository;
import com.rockthecode.ticketing.config.InvalidConfigException;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.statement.PreparedBatch;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Generates a realistic, deterministic demo catalog: ~12 venues with seat-map
 * templates (geometry defined ONCE per venue), ~5 organizers, ~50 events that
 * instantiate per-event state from their venue's template, 3-4 pricing tiers per
 * event, ~200 customers, and a realistic fraction of tickets already sold with
 * matching booking + payment rows.
 *
 * Deterministic by design: fixed RNG seed, fixed date anchor. Two runs against two
 * fresh databases produce the same catalog. Refuses to run against a non-empty DB.
 *
 * Run with: ./gradlew seed
 */
public final class SeedMain {

    // why: a fixed seed and date anchor make the catalog reproducible, so every
    // student's load-test numbers are measured against identical data.
    private static final long RNG_SEED = 42;
    private static final LocalDate DATE_ANCHOR = LocalDate.of(2026, 8, 1);

    private static final int EVENT_COUNT = 50;
    private static final int CUSTOMER_COUNT = 200;
    public static final String DEMO_EMAIL = "ada@example.com";
    public static final String DEMO_PASSWORD = "demo";

    // Demo partner tokens — fixed so labs and recordings can use them verbatim.
    // In production a token is generated once, shown once, and only its hash is kept.
    public static final String PARTNER_TOKEN = "tk_live_tickethub_c8f2a9d4e61b7305";
    public static final String DISABLED_PARTNER_TOKEN = "tk_live_retired_partner_00000000";
    // TicketHub's webhook destination (the compose partner-sink) + shared HMAC secret
    public static final String WEBHOOK_URL = "http://partner-sink:9091/webhooks";
    public static final String WEBHOOK_SECRET = "whsec_demo_f3a9c2e8d1b4a7f0";

    private static final String[] ORGANIZERS = {
            "Northlight Productions", "Bluebird Events Co.", "Cascade Live",
            "Harbourfront Presents", "Red Brick Entertainment",
    };

    private static final String[] ACTS = {
            "The Midnight Owls", "Neon Harbor", "Clara Vance", "Static Bloom",
            "The Paper Kites Revival", "Iron & Cedar", "Velvet Antenna", "Morrow Lane",
            "The Glass Pavilion", "June Atlas", "Signal Fires", "Old Meridian",
            "The Copper Foxes", "Halcyon Drift", "Marta Elling", "Northern Verse",
            "The Tidewater Band", "Echo Cartel", "Silver Birch Quartet", "Damian Cole",
            "The Lantern Parade", "Wren & Willow", "Golden Hour Collective", "The Stray Currents",
            "Aurora Fields",
    };

    private static final String[] EVENT_SUFFIXES = {
            "Live", "World Tour", "Acoustic Night", "In Concert", "Homecoming Show",
            "Summer Session", "Unplugged", "Anniversary Tour",
    };

    private static final String[] VENUES = {
            "Riverside Arena", "The Grand Colosseum", "Orchard Hall", "Pier 42 Pavilion",
            "Metro Music Hall", "The Velvet Room", "Sunset Amphitheatre", "Northgate Stadium",
            "The Foundry", "Civic Opera House", "Lakeview Dome", "Union Square Theatre",
    };

    private static final String[] CITIES = {
            "Riverton", "Marlow", "Ashford", "Bexley", "Coldwater", "Duncairn",
            "Eastvale", "Farrow", "Glenmoor", "Halstead", "Ivybridge", "Kingsmere",
    };

    private static final String[] SECTION_NAMES = {
            "Pit", "Floor", "Lower Bowl A", "Lower Bowl B", "Upper Bowl A", "Upper Bowl B",
            "Balcony A", "Balcony B", "Mezzanine", "Terrace", "Gallery", "Loge",
    };

    private static final String[] STANDING_NAMES = {"Golden Circle", "Front Standing", "General Standing"};

    private static final String[] TIER_LADDER = {"VIP", "Premium", "Standard", "Economy"};

    private static final String[] FIRST_NAMES = {
            "Ava", "Ben", "Chloe", "Daniel", "Elena", "Felix", "Grace", "Hugo",
            "Isla", "Jonas", "Kira", "Liam", "Mara", "Noah", "Olivia", "Petra",
            "Quinn", "Rosa", "Sam", "Tessa",
    };

    private static final String[] LAST_NAMES = {
            "Anders", "Bishop", "Costa", "Dvorak", "Eriksen", "Farkas", "Gallo", "Hoffmann",
            "Ionescu", "Jensen", "Kovacs", "Lindqvist", "Moretti", "Novak", "Okafor", "Petrov",
            "Quintana", "Rossi", "Silva", "Tanaka",
    };

    /** A venue's reusable geometry: sections in display order, seated ones carrying seat ids. */
    private record VenueTemplate(long venueId, String name, List<TemplateSection> sections) {}

    private record TemplateSection(long venueSectionId, boolean standing, List<Long> venueSeatIds) {}

    public static void main(String[] args) {
        Path configPath = Path.of(args.length > 0 ? args[0] : App.DEFAULT_CONFIG_PATH);
        AppConfig config;
        try {
            config = AppConfig.load(configPath);
        } catch (InvalidConfigException e) {
            e.errors().forEach(error -> System.err.println("config error: " + error));
            System.err.println("cannot seed with invalid configuration in " + configPath.toAbsolutePath());
            System.exit(1);
            return;
        }

        Flyway.configure()
                .dataSource(config.dbUrl(), config.dbUser(), config.dbPassword())
                .load()
                .migrate();

        Jdbi jdbi = Jdbi.create(config.dbUrl(), config.dbUser(), config.dbPassword());

        int existingEvents = jdbi.withHandle(h ->
                h.createQuery("select count(*) from events").mapTo(Integer.class).one());
        if (existingEvents > 0) {
            System.err.println("Catalog already contains " + existingEvents
                    + " events — refusing to seed twice.");
            System.err.println("Reset with: docker compose down -v && docker compose up -d postgres");
            System.exit(1);
            return;
        }

        Random rng = new Random(RNG_SEED);
        System.out.println("Seeding catalog (deterministic, seed=" + RNG_SEED + ") ...");

        List<VenueTemplate> venues = jdbi.inTransaction(h -> insertVenues(h, rng));
        System.out.printf("  %d venues with seat-map templates created%n", venues.size());

        List<Long> organizerIds = jdbi.withHandle(SeedMain::insertOrganizers);
        List<Long> customerIds = jdbi.withHandle(h -> insertCustomers(h, rng));
        System.out.printf("  %d customers created (password for all: %s; try %s)%n",
                customerIds.size(), DEMO_PASSWORD, DEMO_EMAIL);
        jdbi.useHandle(SeedMain::insertPartners);
        // S11: the active partner acts for a tenant — attribution starts at the token
        jdbi.useHandle(h -> h.createUpdate(
                        "update partners set organizer_id = :org where status = 'ACTIVE'")
                .bind("org", organizerIds.get(0)).execute());
        System.out.printf("  2 partners created (ACTIVE token: %s; DISABLED token: %s)%n",
                PARTNER_TOKEN, DISABLED_PARTNER_TOKEN);

        long totalSeats = 0;
        long totalSold = 0;
        long totalStandingCapacity = 0;
        long totalStandingSold = 0;
        long totalBookings = 0;
        for (int i = 0; i < EVENT_COUNT; i++) {
            int eventIndex = i;
            EventStats stats = jdbi.inTransaction(handle ->
                    insertEvent(handle, rng, eventIndex, organizerIds, customerIds, venues));
            totalSeats += stats.seats;
            totalSold += stats.sold;
            totalStandingCapacity += stats.standingCapacity;
            totalStandingSold += stats.standingSold;
            totalBookings += stats.bookings;
            if ((i + 1) % 10 == 0) {
                System.out.printf("  %d/%d events seeded...%n", i + 1, EVENT_COUNT);
            }
        }

        System.out.println("Seed complete:");
        System.out.printf("  venues:     %d%n", venues.size());
        System.out.printf("  organizers: %d%n", organizerIds.size());
        System.out.printf("  events:     %d%n", EVENT_COUNT);
        System.out.printf("  seats:      %d (%d sold, %.1f%%)%n",
                totalSeats, totalSold, 100.0 * totalSold / totalSeats);
        System.out.printf("  standing:   %d capacity (%d sold, %.1f%%)%n",
                totalStandingCapacity, totalStandingSold,
                totalStandingCapacity == 0 ? 0.0 : 100.0 * totalStandingSold / totalStandingCapacity);
        System.out.printf("  bookings:   %d%n", totalBookings);
    }

    private record EventStats(int seats, int sold, int standingCapacity, int standingSold, int bookings) {}

    // ---- venue templates: geometry exists exactly once per venue -----------------

    private static List<VenueTemplate> insertVenues(Handle handle, Random rng) {
        List<VenueTemplate> templates = new ArrayList<>();
        for (int v = 0; v < VENUES.length; v++) {
            long venueId = handle.createQuery(
                            "insert into venues (name, city) values (:name, :city) returning id")
                    .bind("name", VENUES[v])
                    .bind("city", CITIES[v])
                    .mapTo(Long.class)
                    .one();

            List<TemplateSection> sections = new ArrayList<>();

            // ~half the venues have a standing area in front
            if (rng.nextDouble() < 0.5) {
                long sectionId = handle.createQuery("""
                                insert into venue_sections (venue_id, name, kind)
                                values (:venueId, :name, 'STANDING') returning id
                                """)
                        .bind("venueId", venueId)
                        .bind("name", pick(rng, STANDING_NAMES))
                        .mapTo(Long.class)
                        .one();
                sections.add(new TemplateSection(sectionId, true, List.of()));
            }

            int seatedCount = 3 + rng.nextInt(4);
            List<String> names = new ArrayList<>(List.of(SECTION_NAMES));
            Collections.shuffle(names, rng);
            for (int s = 0; s < seatedCount; s++) {
                long sectionId = handle.createQuery("""
                                insert into venue_sections (venue_id, name, kind)
                                values (:venueId, :name, 'SEATED') returning id
                                """)
                        .bind("venueId", venueId)
                        .bind("name", names.get(s))
                        .mapTo(Long.class)
                        .one();

                int rowCount = 8 + rng.nextInt(11);
                int seatsPerRow = 12 + rng.nextInt(17);
                PreparedBatch rowBatch = handle.prepareBatch(
                        "insert into venue_rows (venue_section_id, label) values (:sectionId, :label)");
                for (int r = 0; r < rowCount; r++) {
                    rowBatch.bind("sectionId", sectionId).bind("label", rowLabel(r)).add();
                }
                List<Long> rowIds = rowBatch.executePreparedBatch("id").mapTo(Long.class).list();

                PreparedBatch seatBatch = handle.prepareBatch(
                        "insert into venue_seats (venue_row_id, seat_number) values (:rowId, :n)");
                for (long rowId : rowIds) {
                    for (int n = 1; n <= seatsPerRow; n++) {
                        seatBatch.bind("rowId", rowId).bind("n", n).add();
                    }
                }
                List<Long> seatIds = seatBatch.executePreparedBatch("id").mapTo(Long.class).list();
                sections.add(new TemplateSection(sectionId, false, seatIds));
            }
            templates.add(new VenueTemplate(venueId, VENUES[v], sections));
        }
        return templates;
    }

    private static List<Long> insertOrganizers(Handle handle) {
        PreparedBatch batch = handle.prepareBatch("insert into organizers (name) values (:name)");
        for (String name : ORGANIZERS) {
            batch.bind("name", name).add();
        }
        return batch.executePreparedBatch("id").mapTo(Long.class).list();
    }

    /**
     * Everyone gets the same demo password so the storefront and k6 can log in.
     * why: hashes are computed per customer with individual salts anyway — same cost
     * as real registrations (~50ms each), which keeps the login-latency numbers honest.
     */
    private static List<Long> insertCustomers(Handle handle, Random rng) {
        PreparedBatch batch = handle.prepareBatch(
                "insert into customers (email, first_name, last_name, password_hash) values (:email, :first, :last, :hash)");
        batch.bind("email", DEMO_EMAIL)
                .bind("first", "Ada")
                .bind("last", "Lovelace")
                .bind("hash", Passwords.hash(DEMO_PASSWORD))
                .add();
        for (int i = 1; i < CUSTOMER_COUNT; i++) {
            batch.bind("email", "customer" + i + "@example.com")
                    .bind("first", pick(rng, FIRST_NAMES))
                    .bind("last", pick(rng, LAST_NAMES))
                    .bind("hash", Passwords.hash(DEMO_PASSWORD))
                    .add();
        }
        return batch.executePreparedBatch("id").mapTo(Long.class).list();
    }

    // ---- events: instantiate per-event state from the venue template -------------

    private static EventStats insertEvent(Handle handle, Random rng, int index,
                                          List<Long> organizerIds, List<Long> customerIds,
                                          List<VenueTemplate> venues) {
        long organizerId = organizerIds.get(index % organizerIds.size());
        VenueTemplate venue = venues.get(rng.nextInt(venues.size()));
        String name = ACTS[index % ACTS.length] + " — " + pick(rng, EVENT_SUFFIXES);

        String status = statusFor(index);
        OffsetDateTime startsAt = switch (status) {
            case "COMPLETED" -> at(DATE_ANCHOR.minusDays(30 + rng.nextInt(90)), rng);
            default -> at(DATE_ANCHOR.plusDays(rng.nextInt(150)), rng);
        };

        long eventId = handle.createQuery("""
                        insert into events (organizer_id, venue_id, name, starts_at, status)
                        values (:organizerId, :venueId, :name, :startsAt, :status)
                        returning id
                        """)
                .bind("organizerId", organizerId)
                .bind("venueId", venue.venueId())
                .bind("name", name)
                .bind("startsAt", startsAt)
                .bind("status", status)
                .mapTo(Long.class)
                .one();

        // pricing tiers: 3-4, prices descending from a per-event top price
        int tierCount = 3 + rng.nextInt(2);
        int[] tierPrices = new int[tierCount];
        int price = (120 + rng.nextInt(150)) * 100;
        for (int t = 0; t < tierCount; t++) {
            tierPrices[t] = price;
            price = (int) (price * (0.60 + rng.nextDouble() * 0.20)) / 100 * 100;
        }
        PreparedBatch tierBatch = handle.prepareBatch(
                "insert into pricing_tiers (event_id, name, price_minor_units) values (:eventId, :name, :price)");
        for (int t = 0; t < tierCount; t++) {
            tierBatch.bind("eventId", eventId).bind("name", TIER_LADDER[t]).bind("price", tierPrices[t]).add();
        }
        List<Long> tierIds = tierBatch.executePreparedBatch("id").mapTo(Long.class).list();

        double soldFraction = soldFractionFor(status, rng);
        int totalSeats = 0;
        int totalSold = 0;
        int standingCapacity = 0;
        int standingSold = 0;
        int bookingCount = 0;
        int seatedIndex = 0;
        int seatedTotal = (int) venue.sections().stream().filter(s -> !s.standing()).count();

        for (TemplateSection section : venue.sections()) {
            if (section.standing()) {
                // per-event decision: most shows open the standing area, some keep it closed
                if (rng.nextDouble() < 0.8) {
                    int capacity = 300 + rng.nextInt(1201);
                    int standingTier = rng.nextInt(tierCount);
                    long sectionId = handle.createQuery("""
                                    insert into sections (event_id, venue_section_id, standing_capacity, pricing_tier_id)
                                    values (:eventId, :venueSectionId, :capacity, :tierId)
                                    returning id
                                    """)
                            .bind("eventId", eventId)
                            .bind("venueSectionId", section.venueSectionId())
                            .bind("capacity", capacity)
                            .bind("tierId", tierIds.get(standingTier))
                            .mapTo(Long.class)
                            .one();
                    int sold = (int) (capacity * soldFraction);
                    bookingCount += insertStandingBookings(handle, rng, eventId, customerIds,
                            startsAt, sectionId, sold, tierPrices[standingTier]);
                    standingCapacity += capacity;
                    standingSold += sold;
                }
                continue;
            }

            // seated: one instance section row + one sellable seat per template seat
            handle.createUpdate("""
                            insert into sections (event_id, venue_section_id)
                            values (:eventId, :venueSectionId)
                            """)
                    .bind("eventId", eventId)
                    .bind("venueSectionId", section.venueSectionId())
                    .execute();

            // front seated sections get the expensive tiers
            int tierIndex = Math.min(seatedIndex * tierCount / Math.max(1, seatedTotal), tierCount - 1);
            seatedIndex++;

            List<Long> venueSeatIds = section.venueSeatIds();
            int soldCount = (int) (venueSeatIds.size() * soldFraction);
            List<Integer> order = new ArrayList<>(venueSeatIds.size());
            for (int n = 0; n < venueSeatIds.size(); n++) {
                order.add(n);
            }
            Collections.shuffle(order, rng);
            boolean[] sold = new boolean[venueSeatIds.size()];
            for (int n = 0; n < soldCount; n++) {
                sold[order.get(n)] = true;
            }

            PreparedBatch seatBatch = handle.prepareBatch("""
                    insert into seats (event_id, venue_seat_id, pricing_tier_id, status)
                    values (:eventId, :venueSeatId, :tierId, :status)
                    """);
            for (int n = 0; n < venueSeatIds.size(); n++) {
                seatBatch.bind("eventId", eventId)
                        .bind("venueSeatId", venueSeatIds.get(n))
                        .bind("tierId", tierIds.get(tierIndex))
                        .bind("status", sold[n] ? "SOLD" : "AVAILABLE")
                        .add();
            }
            List<Long> seatIds = seatBatch.executePreparedBatch("id").mapTo(Long.class).list();

            // bookings covering the sold seats, in groups of 1-6
            List<Integer> soldIndexes = order.subList(0, soldCount);
            int cursor = 0;
            while (cursor < soldIndexes.size()) {
                int groupSize = Math.min(1 + rng.nextInt(6), soldIndexes.size() - cursor);
                List<Integer> group = soldIndexes.subList(cursor, cursor + groupSize);
                cursor += groupSize;

                long total = (long) group.size() * tierPrices[tierIndex];
                OffsetDateTime createdAt = startsAt.minusDays(1 + rng.nextInt(45)).minusMinutes(rng.nextInt(1440));
                long bookingId = insertConfirmedBooking(handle, rng, eventId, customerIds, total, createdAt);

                PreparedBatch bookingSeatBatch = handle.prepareBatch(
                        "insert into booking_seats (booking_id, seat_id, price_minor_units) values (:bookingId, :seatId, :price)");
                for (int seatIndex : group) {
                    bookingSeatBatch.bind("bookingId", bookingId)
                            .bind("seatId", seatIds.get(seatIndex))
                            .bind("price", tierPrices[tierIndex])
                            .add();
                }
                bookingSeatBatch.execute();
                bookingCount++;
            }
            totalSeats += venueSeatIds.size();
            totalSold += soldCount;
        }

        return new EventStats(totalSeats, totalSold, standingCapacity, standingSold, bookingCount);
    }

    /** Every seeded booking is CONFIRMED with a matching SUCCEEDED payment row. */
    private static long insertConfirmedBooking(Handle handle, Random rng, long eventId,
                                               List<Long> customerIds, long total, OffsetDateTime createdAt) {
        long customerId = customerIds.get(rng.nextInt(customerIds.size()));
        long bookingId = handle.createQuery("""
                        insert into bookings (event_id, customer_id, status, total_minor_units, created_at)
                        values (:eventId, :customerId, 'CONFIRMED', :total, :createdAt)
                        returning id
                        """)
                .bind("eventId", eventId)
                .bind("customerId", customerId)
                .bind("total", total)
                .bind("createdAt", createdAt)
                .mapTo(Long.class)
                .one();
        handle.createUpdate("""
                        insert into payments (booking_id, amount_minor_units, status, gateway_payment_id, created_at)
                        values (:bookingId, :amount, 'SUCCEEDED', :gatewayId, :createdAt)
                        """)
                .bind("bookingId", bookingId)
                .bind("amount", total)
                .bind("gatewayId", "pay_seed_" + bookingId)
                .bind("createdAt", createdAt)
                .execute();
        return bookingId;
    }

    /** Groups {@code count} standing tickets into bookings of 1-6 tickets. Returns bookings created. */
    private static int insertStandingBookings(Handle handle, Random rng, long eventId,
                                              List<Long> customerIds, OffsetDateTime startsAt,
                                              long sectionId, int count, int priceMinorUnits) {
        int bookings = 0;
        int remaining = count;
        while (remaining > 0) {
            int groupSize = Math.min(1 + rng.nextInt(6), remaining);
            remaining -= groupSize;
            OffsetDateTime createdAt = startsAt.minusDays(1 + rng.nextInt(45)).minusMinutes(rng.nextInt(1440));
            long bookingId = insertConfirmedBooking(handle, rng, eventId, customerIds,
                    (long) groupSize * priceMinorUnits, createdAt);
            PreparedBatch batch = handle.prepareBatch(
                    "insert into standing_tickets (booking_id, section_id, price_minor_units) values (:bookingId, :sectionId, :price)");
            for (int i = 0; i < groupSize; i++) {
                batch.bind("bookingId", bookingId).bind("sectionId", sectionId).bind("price", priceMinorUnits).add();
            }
            batch.execute();
            bookings++;
        }
        return bookings;
    }

    private static String statusFor(int index) {
        return switch (index) {
            case 11, 37 -> "CANCELLED";
            case 5, 23, 42 -> "COMPLETED";
            default -> "ON_SALE";
        };
    }

    /** Each partner acts through a service-account customer; only token HASHES are stored. */
    private static void insertPartners(Handle h) {
        long hubCustomer = h.createQuery(
                        "insert into customers (email, first_name, last_name, password_hash) values (:e, :f, :l, :p) returning id")
                .bind("e", "service+tickethub@example.com")
                .bind("f", "TicketHub")
                .bind("l", "(service account)")
                .bind("p", Passwords.hash(DEMO_PASSWORD))
                .mapTo(Long.class).one();
        long retiredCustomer = h.createQuery(
                        "insert into customers (email, first_name, last_name, password_hash) values (:e, :f, :l, :p) returning id")
                .bind("e", "service+retired@example.com")
                .bind("f", "Retired Partner")
                .bind("l", "(service account)")
                .bind("p", Passwords.hash(DEMO_PASSWORD))
                .mapTo(Long.class).one();
        long hubId = new PartnerRepository().insert(h, "TicketHub", Tokens.sha256Hex(PARTNER_TOKEN),
                "ACTIVE", hubCustomer);
        new PartnerRepository().insert(h, "Retired Partner", Tokens.sha256Hex(DISABLED_PARTNER_TOKEN),
                "DISABLED", retiredCustomer);
        // TicketHub's webhook: booking.created lands at the compose partner-sink.
        // (The hostname resolves on the compose network; local runs deliver via
        // localhost thanks to the port mapping only when the app also runs in compose.)
        new WebhookRepository().insert(h, hubId, WEBHOOK_URL, WEBHOOK_SECRET);
    }

    private static double soldFractionFor(String status, Random rng) {
        return switch (status) {
            case "COMPLETED" -> 0.70 + rng.nextDouble() * 0.25;
            case "CANCELLED" -> 0.05 + rng.nextDouble() * 0.20;
            default -> rng.nextDouble() < 0.30
                    ? 0.0
                    : 0.05 + rng.nextDouble() * 0.60;
        };
    }

    private static OffsetDateTime at(LocalDate date, Random rng) {
        return date.atTime(18 + rng.nextInt(3), 0).atOffset(ZoneOffset.UTC);
    }

    /** A, B, ... Z, AA, AB, ... */
    private static String rowLabel(int index) {
        StringBuilder label = new StringBuilder();
        int n = index;
        do {
            label.insert(0, (char) ('A' + n % 26));
            n = n / 26 - 1;
        } while (n >= 0);
        return label.toString();
    }

    private static String pick(Random rng, String[] values) {
        return values[rng.nextInt(values.length)];
    }
}
