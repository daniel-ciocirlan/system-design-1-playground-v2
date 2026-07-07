# Ticketing — S0 baseline

A small, production-shaped event-ticketing backend: organizers own events, events have
a real seat map with pricing tiers, and clients browse availability and book tickets.
A **section** is a named area of an event's venue and comes in two kinds: `SEATED`
("Balcony A" — rows of individually sold seats) and `STANDING` ("Golden Circle" — no
seats, a capacity sold as standing tickets). Booking is a **naive direct write** — one
service-layer transaction that checks availability (seat status / remaining standing
capacity) and writes. That naivety is deliberate:
this service is the S0 baseline of a system-design course, and later stations exist to
expose and fix exactly the weaknesses this version ships with. Keep it naive.

This is an intentionally **framework-free** baseline: no Spring, no DI container, no
ORM. Every connection, transaction boundary, and dependency is wired by hand so the
mechanics stay visible.

## Run it

```bash
docker compose up --build -d     # postgres + app; app is healthy only once /ready passes
./gradlew seed                   # deterministic catalog: 5 organizers, 50 events, ~62k seats + ~18k standing capacity, partial sales
curl localhost:8080/events | jq  # browse
```

The app runs Flyway migrations at boot and refuses to start (exit non-zero) if the
config file is missing/invalid or the database is unreachable. The seed task refuses to
run twice; reset with `docker compose down -v`.

## Load test

```bash
docker compose --profile load run --rm k6            # 2m baseline: browse @ 20 rps, book @ 5 rps
K6_DURATION=30s docker compose --profile load run --rm k6   # shorter run
```

The baseline script reports p50/p95/p99 latency per path (`list_events`, `event_detail`,
`availability`, `create_booking`) plus throughput. Booking `409`s (lost the race for a
seat) are counted separately as `booking_conflict` — they are correct behavior, not
errors. These numbers are the measurement backbone for every later station.

## Tests

```bash
./gradlew test    # integration tests against a real Postgres via Testcontainers (never H2)
```

Covers the booking path end-to-end over HTTP (seats become SOLD, booking rows exist,
409/404/400 contract, correlation-id echo) and the availability repository seam.

## Architecture

```
HTTP (Javalin)          http/*Controller      parse/validate input, serialize output — no business logic
   │
Service                 service/*Service      business rules; OWNS transaction boundaries
   │
Repository              repository/*          hand-written SQL against a Handle it is GIVEN
   │
PostgreSQL 16           Flyway migrations, HikariCP pool
```

Everything is wired by hand in `bootstrap/CompositionRoot.java` — construction order
*is* the dependency graph: config → pool → migrations → JDBI → repositories → services
→ controllers.

**The rule that must not be broken:** transaction boundaries live in the **service
layer**. A service method opens the transaction (`jdbi.inTransaction(...)`), passes the
handle to one or more repository methods, and commits or rolls back as a unit —
see `BookingService.book`. Repositories never open transactions. A later station
depends on this boundary staying visible and service-owned.

Known-naive by design (do not fix in S0): booking is check-then-write with no holds,
on both ticket kinds — under concurrency two requests can both pass the availability
check, so the same seat can be sold twice (`booking_seats.seat_id` is deliberately not
unique) and a standing section can be oversold past capacity (deliberately no DB-level
capacity guard). A later station demonstrates and fixes this.

## Configuration (properties file, validated at boot)

The app takes a config file path as its first argument, defaulting to
`config/application.properties` (localhost values, used by local runs and
`./gradlew seed`). In compose, `config/docker.properties` is mounted over that default
path. Validation is fail-fast and reports **all** problems at once.

| Property | Required | Default | Notes |
|---|---|---|---|
| `db.url` | yes | — | `jdbc:postgresql://...` |
| `db.user` | yes | — | |
| `db.password` | yes | — | |
| `db.pool-size` | no | `10` | Hikari max = min (fixed-size pool) |
| `db.connection-timeout-ms` | no | `5000` | also the boot fail-fast timeout |
| `db.validation-timeout-ms` | no | `1000` | must be ≤ connection timeout |
| `http.port` | no | `8080` | |
| `log.level` | no | `INFO` | applied to the root logger at boot |

Seed against a different database: `./gradlew seed -PconfigFile=path/to/other.properties`.

## Operations

- `GET /health` — liveness; cheap, no DB.
- `GET /ready` — readiness; borrows a pooled connection and pings the DB, 503 until it can.
- **Graceful shutdown** on SIGTERM: readiness flips to 503, new requests get a structured
  503 `SHUTTING_DOWN`, in-flight requests drain (up to 10s), then the HTTP server stops and
  the pool closes. Each step is logged.
- **Logs are JSON** (one object per line) and every request-scoped line carries a
  `correlationId` — taken from an inbound `X-Correlation-Id` header or generated, and
  echoed back on the response.
- **Errors are uniform:** `{ "code", "message", "traceId" }`, plus `fields` with per-field
  detail on validation failures. Stack traces never reach clients; they are logged
  server-side keyed by the same traceId.

## Endpoints

| Method | Path | Notes |
|---|---|---|
| GET | `/events?limit=&offset=` | paginated list |
| GET | `/events/{id}` | detail + sections/tiers summary |
| GET | `/events/{id}/availability` | full seat map with statuses + standing capacity per section |
| POST | `/events/{id}/bookings` | `{customerName, seatIds[], standing: [{sectionId, quantity}]}` — any mix, → 201, 409 on conflict |
| GET | `/organizers/{id}/events` | events per organizer |
| GET | `/health`, `/ready` | liveness / readiness |

## Dependencies beyond the pinned stack

- `jackson-databind` + `jackson-datatype-jsr310` — Javalin's JSON mapper needs a Jackson
  on the classpath; also used for explicit request-body parsing.
- `net.logstash.logback:logstash-logback-encoder` — Logback has no built-in JSON encoder;
  this is the standard one.
- `org.flywaydb:flyway-database-postgresql` — Flyway ≥10 ships Postgres support as a
  separate artifact.
