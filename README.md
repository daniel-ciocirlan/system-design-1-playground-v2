# Ticketing — course backend

A small, production-shaped event-ticketing backend: organizers put on events at
venues, a venue's seat map is defined once and reused across shows, customers log in,
pick tickets, and pay through a payment gateway. A **section** is a named area of an event's venue and comes in two
kinds: `SEATED` ("Balcony A" — rows of individually sold seats) and `STANDING`
("Golden Circle" — no seats, a capacity sold as standing tickets). Checkout is a
three-step flow: one service-layer transaction claims the tickets and creates a
`PENDING` booking, the gateway is charged, and a second transaction settles the
booking `CONFIRMED` or `FAILED`. This service is the evolving artifact of a
system-design course — it started as the S0 baseline and grows one station at a time.

This is an intentionally **framework-free** baseline: no Spring, no DI container, no
ORM. Every connection, transaction boundary, and dependency is wired by hand so the
mechanics stay visible. The "payment gateway" is `payment-sim`, a ~150-line fake
Stripe in this repo (fixed 100ms latency, configurable decline rate) that runs as its
own container.

## Run it

```bash
docker compose up --build -d     # postgres + streaming replica + redis + payment-sim + partner-sink + nginx + app-blue/app-green
./gradlew seed                   # deterministic catalog: 50 events, ~62k seats + standing, 200 customers, partial sales
open http://localhost:8080          # demo storefront (log in: ada@example.com / demo)
curl localhost:8080/v1/events | jq  # or browse the API directly
```

The storefront is one static HTML page (vanilla JS, no build step) served by the app —
a camera lens on the API, not a deliverable. View-source is the code.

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

## Scoreboard & gauntlet

[`SCOREBOARD.md`](SCOREBOARD.md) tracks what this system survives, station by
station, with the before/after numbers. The attacks themselves never retire:

```bash
./labs/gauntlet/gauntlet.sh   # replay every attack that ever broke this system — must stay green
```

And the two closing rituals (S12): the **untouched** S0 load profile against
the final system, and every station tag proven still alive:

```bash
./labs/close/compare.sh                 # side-by-side vs the numbers recorded at S0
./labs/close/check_tags.sh s0 s6 s12    # any chapter of the course still runs (spot-check)
```

## Observability

The app exports metrics at `GET /metrics` in Prometheus text format — **hand-rolled**
(`metrics/` package: a counter is a `LongAdder`, a histogram is an array of buckets,
a gauge is a supplier; the exposition is a page of text). No agent, no Micrometer:
the whole distance from "code did a thing" to "a graph shows it" is three small files.

- **RED per route** — `http_requests_total{route,method,status}` +
  `http_request_duration_ms` histograms, recorded by one before/after filter pair.
  Routes are labeled by *pattern* (`/v1/events/{id}`), never raw paths.
- **Saturation** — Hikari pool gauges (`db_pool_connections{state}`,
  `db_pool_waiting_threads`) straight off the pool's MXBean.
- **The async floor** — `outbox_pending`, `outbox_oldest_pending_age_seconds`,
  `outbox_dead`, `holds_active`, `bookings_pending`,
  `webhook_deliveries_total{outcome}`, and `worker_last_run_age_seconds{worker}`
  (a growing age = a dead background loop, the failure logs can only show as silence).
  DB-derived gauges are refreshed on the **sweeper's tick**, never at scrape time —
  `/metrics` reads memory only, so the dashboard stays alive precisely when the pool
  is starved.

Dashboards (Prometheus + Grafana, provisioned, one command):

```bash
docker compose --profile obs up -d     # Grafana: http://localhost:3001  (Prometheus: :9092)
```

**Tracing across the async boundary:** the correlation id a request arrives with (or
is assigned) is stamped onto every outbox row it creates (V8); the delivery worker
re-enters that id in its MDC and sends it as `X-Correlation-Id` on the webhook POST.
One id, one grep, whole story — request, settle, delivery attempts, and the partner's
own receipt. `labs/s6/find_webhook.sh <correlation-id>` runs that drill.

## Tests

```bash
./gradlew test    # integration tests against a real Postgres via Testcontainers (never H2)
```

Covers the booking path end-to-end over HTTP (seats become SOLD, booking rows exist,
409/404/400 contract, correlation-id echo) and the availability repository seam.

## Architecture

```mermaid
flowchart TD
    C["clients: storefront · partner integrations · k6"] -->|HTTP :8080| N["nginx — the front door<br/>round-robin + argued retry policy"]
    N --> H1["app-blue"]
    N --> H2["app-green"]
    H1 --> S["service/*Service<br/>business rules — OWNS transaction boundaries"]
    H2 --> S
    S --> RR["ReadRouter (S9)<br/>reads.route = primary | replica | ryw"]
    S --> R["repository/*<br/>hand-written SQL against a Handle it is GIVEN"]
    R --> P[("PostgreSQL 16 primary<br/>writes, sessions, RYW-gated reads")]
    RR -->|"routed reads"| RP[("postgres-replica<br/>streaming replication, hot standby")]
    RR --> P
    P -.->|WAL| RP
    S --> CA["CacheClient (S10)<br/>cache-aside + invalidation + single-flight"]
    CA --> RD[("redis<br/>hot-read responses, TTL + floor tokens")]
    S -->|"charge (synchronous, no txn held)"| G["payment-sim<br/>fake gateway, pinned 100ms"]
    M["Prometheus + Grafana<br/>(profile obs)"] -.->|"pull /metrics every 5s, per replica"| H1
    M -.-> H2
```

**Two app replicas, one front door (since S7; stateless since S8):** `app-blue`
and `app-green` are named services (stable DNS for nginx and Prometheus);
neither publishes a port — all traffic enters through nginx on :8080,
round-robin. Sessions live in the database (V11, hashed at rest), so any
replica serves any customer and a deploy logs nobody out. nginx's retry policy
is argued line-by-line in [`nginx/nginx.conf`](nginx/nginx.conf) — it retries
only the provably-safe cases (connection never made; the drain guard's pre-work
503) and deliberately not timeouts or 502s, which can arrive mid-charge.

**Read pressure (since S9):** a second postgres follows the primary over
streaming replication (`postgres-replica`, psql window on host port 5433), and
plain reads — event list/detail, availability, my-bookings — go through the
hand-rolled [`ReadRouter`](src/main/java/com/rockthecode/ticketing/db/ReadRouter.java)
(`reads.route = primary | replica | ryw`). Replication is asynchronous, so the
replica serves the recent past; **read-your-writes** closes the one gap a buyer
would notice: every availability-changing write answers with an
`X-Consistency-Token` (the primary's post-commit WAL position), and a read
carrying the token runs on the replica only if it has replayed past it —
otherwise the primary answers (see `docs/api.md`). Writes, transactional work,
and session lookups never route. The replica is capacity, not a dependency: if
it is down, routed reads fall back to the primary and a counter records the
save. `./labs/s9/lag.sh 5s` makes the staleness physics visible on demand;
`./labs/s9/stale_read.sh` measures them.

**The cache (since S10):** the two hot reads — availability and event detail —
are cache-aside in Redis via a hand-rolled
[`CacheClient`](src/main/java/com/rockthecode/ticketing/cache/CacheClient.java)
(plain Jedis — the **one new dependency** this station adds; no Spring Cache,
no annotations). What's cached is the serialized *response* (`avail:{id}`,
`event:{id}`), TTL `cache.ttl-seconds` with ±10% jitter. Three rules keep it
honest, each earned by a measured failure: **every availability-changing write
invalidates its key post-commit** (booking, holds, the sweeper, the reconciler
— a sale is visible to the very next read, not TTL-later); **misses are
single-flight** (one loader per key per process — a 64-reader expiry herd
collapses to one load per app replica); and **fills are floor-gated** — each
invalidation stores the write's WAL position, and the refill must read
at-or-past it, so a fill from the lagging replica can never re-cache the
pre-sale past (the S9 token, reused as the cache's own freshness proof).
Token-carrying reads bypass the cache entirely; a dead Redis degrades into
misses, never failures. `labs/s10/` stages the burn, the stampede, and the
replica×cache compounding coda.

**Tenancy (since S11):** organizers are tenants, and the platform knows it.
Every event-scoped request is **attributed** to the organizer whose data it
touches (per-tenant request counters + a `tenant=org-N` tag on every log line
of the request), and **admission-controlled**: a per-tenant token bucket
(`tenant.max-rps`, burst 2×) sheds excess with `429 TENANT_OVER_CAPACITY` —
one tenant's on-sale stampede costs that tenant, not everyone's p99 (measured:
a 52× bystander degradation returned to ~baseline). A tenant can also be
**extracted** to its own database (`postgres-tenant-a`, host port 5434): the
routing table `tenant.route.<organizerId>=<jdbc-url>` is read from config and
wired visibly in
[`TenantDatasources`](src/main/java/com/rockthecode/ticketing/tenancy/TenantDatasources.java)
— data plane per extracted tenant; control plane (customers, sessions, partner
auth, the event directory) stays shared. Extraction is an *operation*, not a
code state: the table is normally empty, and `labs/s11/migrate_tenant.sh` is
the runbook (quiesce gate, closure audit, checksums, one-line cutover,
rehearsed rollback). The decision record, with the measured cost table:
[`docs/adr/0001-tenant-isolation.md`](docs/adr/0001-tenant-isolation.md).

**Going global (S12):** there is no second region — there is a measurement.
`labs/s12/wan.sh` puts an adjustable ocean between the app and its primary
(toxiproxy in compose, profile `wan`; writes cross it, reads don't — the
replica and cache are already the "read edge"). Measured: a checkout is ~19
round trips with the database, so +50ms of distance costs ~1s of checkout,
and at +300ms the connection pool — not the code — becomes the failure
(the rung table lives in [`labs/s12/README.md`](labs/s12/README.md)). The
course closes with a decision, not a deployment: write your own multi-region
ADR ([`docs/adr/template.md`](docs/adr/template.md)) before reading the
reference ([`docs/adr/0002-multi-region.md`](docs/adr/0002-multi-region.md)).

**Deploys:** `./deploy.sh` is a health-gated rolling replace — build, then per
replica: recreate → wait for its own `/ready` → `nginx -s reload` (re-resolve the
new container IP) → next. Watch one under load:

```bash
K6_SCRIPT=deploy.js docker compose --profile load run --rm k6   # in one terminal
./deploy.sh                                                     # in another; zero failed requests
```

Schema changes follow the expand→migrate→contract discipline (see V9/V10 and
`labs/s7/`): structure in migrations, data in `labs/s7/backfill.sh`-style online
batches, the contract shipped last and alone.

Everything is wired by hand in `bootstrap/CompositionRoot.java` — construction order
*is* the dependency graph: config → pool → migrations → JDBI → repositories → services
→ controllers → background workers.

**The second clock:** two visible virtual-thread loops in `background/` (started by
`main()`, never by tests): the **Sweeper** expires abandoned holds and reconciles
stale PENDING bookings against the payment gateway's own ledger; the **OutboxWorker**
delivers `booking.created` webhooks written transactionally with their bookings —
signed (HMAC-SHA256), retried with exponential backoff, at-least-once (consumers
dedupe on `X-Webhook-Delivery`). The partner's receiver in this repo is
`labs/partner-sink/` — note the app has no compose dependency on it; bookings
succeed with the receiver slow, down, or on fire.

**The rule that must not be broken:** transaction boundaries live in the **service
layer**. A service method opens the transaction (`jdbi.inTransaction(...)`), passes the
handle to one or more repository methods, and commits or rolls back as a unit —
see `BookingService.book`. Repositories never open transactions.

The checkout — the write path everything in this course orbits:

```mermaid
sequenceDiagram
    participant C as Customer
    participant B as BookingService
    participant DB as Postgres
    participant G as payment-sim
    C->>B: POST /v1/events/{id}/bookings
    B->>DB: txn 1 — validate, claim inventory, insert PENDING booking
    DB-->>B: commit
    B->>G: charge (~100ms; no DB transaction held while waiting)
    G-->>B: SUCCEEDED / DECLINED
    B->>DB: txn 2 — settle CONFIRMED, or FAILED + release inventory
    DB-->>B: commit
    B-->>C: 201 CONFIRMED / 402 PAYMENT_DECLINED
```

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
| `db.replica-url` | no | — | the streaming replica; absent = every read runs on the primary |
| `db.replica-pool-size` | no | `10` | read-only pool; boot succeeds even if the replica is down |
| `reads.route` | no | `primary` | `primary` \| `replica` \| `ryw` — where routed reads run; `ryw` honors `X-Consistency-Token` (read-your-writes) |
| `cache.url` | no | — | Redis for cache-aside on availability + event detail; absent = no cache |
| `cache.ttl-seconds` | no | `30` | the honesty knob: the oldest answer the cache may serve (±10% jitter); invalidation usually beats it |
| `tenant.route.<organizerId>` | no | — | an extracted tenant's own database (jdbc url); normally absent — extraction is an operation (`labs/s11/`) |
| `tenant.max-rps` | no | `250` | per-tenant event-scoped request-rate budget (burst 2×, per app process); excess shed with 429 |
| `http.port` | no | `8080` | |
| `log.level` | no | `INFO` | applied to the root logger at boot |
| `payment.base-url` | no | `http://localhost:9090` | the payment gateway (payment-sim) |
| `payment.timeout-ms` | no | `2000` | charge call timeout; on timeout the booking stays PENDING |
| `db.booking-isolation-level` | no | `READ_COMMITTED` | isolation for the booking claim transaction (`REPEATABLE_READ`/`SERIALIZABLE` supported) |
| `holds.ttl-seconds` | no | `300` | how long a hold owns its inventory |
| `sweeper.interval-ms` | no | `5000` | the second clock's tick: hold expiry + PENDING-booking reconciliation |
| `sweeper.batch-size` | no | `100` | rows per sweep/delivery pass |
| `sweeper.reconcile-after-ms` | no | `10000` | how stale a PENDING booking must be before the gateway is asked about it (must exceed the gateway's worst case) |
| `outbox.poll-interval-ms` | no | `500` | webhook delivery worker cadence |
| `outbox.retry-base-ms` | no | `2000` | exponential backoff base for failed deliveries |
| `outbox.max-attempts` | no | `8` | delivery attempts before a row is parked DEAD |

payment-sim has its own knobs: `PAYMENT_LATENCY_MS` (default 100 — pinned and
deterministic, a lab control) and `PAYMENT_DECLINE_RATE` (default 0.0) as env, plus
a runtime dial — `POST :9090/admin/knobs {"latencyMs": …, "declineRate": …}`
(`labs/s4/slow_gateway.sh` wraps it).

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

The consumer API is **versioned under `/v1`** — the full contract (versioning
policy, pagination, the error-code catalog) lives in [`docs/api.md`](docs/api.md)
and is enforced by a test that fails the build when the catalog drifts from the
code. Old unversioned paths return a structured 404 pointing at the `/v1`
equivalent.

| Method | Path | Auth | Notes |
|---|---|---|---|
| POST | `/v1/auth/login` | — | `{email, password}` → `{token, customer}` (bearer token) |
| GET | `/v1/auth/me` | ✓ | current customer |
| GET | `/v1/events?limit=&cursor=` | — | cursor-paginated list: follow `nextCursor` until `null`; `offset` is rejected with a helpful 400 |
| GET | `/v1/events/{id}` | — | detail + sections/tiers summary |
| GET | `/v1/events/{id}/availability` | — | full seat map with statuses + standing capacity per section |
| POST | `/v1/events/{id}/bookings` | ✓ | `{seatIds[], standing: [{sectionId, quantity}]}` — any mix → 201 CONFIRMED, 409 conflict, 402 declined, 502 gateway down. Send an `Idempotency-Key` header to make retries safe: same key + same body replays the original response byte-identically (see docs/api.md) |
| POST | `/v1/events/{id}/holds` | ✓ | same body, no charge: exclusive claim with a 5-minute TTL; held inventory is invisible to other buyers |
| POST | `/v1/holds/{id}/confirm` | ✓ | charge + convert the hold into a booking, atomically; idempotent through the hold itself |
| DELETE | `/v1/holds/{id}` | ✓ | release early (idempotent); expiry releases automatically via the sweeper |
| GET | `/v1/me/bookings` | ✓ | the customer's bookings with status |
| GET | `/v1/organizers/{id}/events` | — | events per organizer |
| GET | `/health`, `/ready` | — | liveness / readiness (unversioned: their consumer is the infrastructure) |
| GET | `/metrics` | — | Prometheus text format, rendered from memory (unversioned: ops surface) |
| GET | `/` | — | demo storefront (static page) |

`labs/partner-sim/` contains a zero-dependency consumer simulator that walks the
whole API and strictly asserts every response shape against the contract:

```bash
node labs/partner-sim/partner-sim.mjs   # PARTNER-SIM OK — N shape checks passed
```

Seeded demo login: `ada@example.com` / `demo` (plus `customer1..199@example.com`, same
password — k6 logs in as these).

**Two consumer types, one `Authorization: Bearer` header:** customers hold session
tokens from `/v1/auth/login` — stored in the **database** (SHA-256 at rest, 30-day
TTL, expired rows swept by the second clock), so any replica honors any login and
deploys log nobody out; partners hold static tokens (seeded demo:
`tk_live_tickethub_c8f2a9d4e61b7305`, printed by `./gradlew seed`) stored as SHA-256
hashes and revocable without a deploy. A revoked partner gets `403`, an unknown
credential `401` — deliberately distinct. Threat model: [`docs/security.md`](docs/security.md).

## Dependencies beyond the pinned stack

- `jackson-databind` + `jackson-datatype-jsr310` — Javalin's JSON mapper needs a Jackson
  on the classpath; also used for explicit request-body parsing.
- `net.logstash.logback:logstash-logback-encoder` — Logback has no built-in JSON encoder;
  this is the standard one.
- `org.flywaydb:flyway-database-postgresql` — Flyway ≥10 ships Postgres support as a
  separate artifact.
