# Build plan — station milestones for the Claude session

Dev-facing companion to `toc.md`. Each station is a milestone to implement **one at a
time, in order**. A milestone is not just the "preferred" solution — the **break must
be built too**: every anomaly needs a reproducible demonstration before its fix
exists, because the recording shows the failure first.

---

## Session onboarding — read this first if you are a fresh session

**Status board (update this after every milestone):**

| Item | State |
|---|---|
| Last completed milestone | **M12 (S12)** — going global (the close): NO second region built — one physics lab, one decision discipline, two closing rituals. Toxiproxy in compose (profile `wan`, no host ports, CLI-driven via exec); `labs/s12/wan.sh` = the distance knob (entering/leaving the ocean is an OPERATION: db.url swap toxiproxy<->postgres via inode-preserving python + app restart; the rung 0/50/150/300ms is a latency toxic, instant). Reads untouched by construction (replica+cache local = the multi-region read-replica shape). THE RUNG TABLE (60s S0-profile each): +50ms → booking med 121.7ms→**1.08s** = pure physics, a measured **~19 round trips per checkout** ((1080−122)/50 — the hero number); +150ms → med 4.84s but min 2.98s = the 19-RTT floor, the gap is POOL QUEUEING (S8's math at distance; 24 dropped iterations); +300ms → med 16.3s + **1.07% hard 500s** (Hikari acquire timeout, `active=10 waiting=42`, readiness probe tripped once) — distance alone crossed from latency to availability problem. Login ~2.5 RTTs; availability ~2ms at every rung. ADR machinery: `docs/adr/template.md` (house rules distilled + the write-yours-FIRST student exercise) + reference `docs/adr/0002-multi-region.md` (one write home PER TENANT — S11 extraction re-aimed as placement/residency tool; reads already global; never multi-master on contested data w/ both price lists cited (Spanner commit-wait, DynamoDB LWW); shrink the 19-RTT conversation first — S8 async door; discriminating question: "is this data contested across regions?"). CLOSING RITUALS: `labs/close/compare.sh` runs the UNTOUCHED baseline.js and prints side-by-side vs the S0 table **parsed from s0.md at runtime** (recorded: booking p95 116→121.47 ×1.05, availability MED 9.6→2.57ms but p95 ×1.15, login p99 IMPROVED 58.7→56.0, list ×1.78/detail ×2.02 p95 — small numbers make dramatic ratios, 0 failures, 570 bookings vs 601 = arena wear); `labs/close/check_tags.sh` = archaeology (every tag → throwaway worktree → full test suite). GOTCHAS: k6 `dropped_iterations` is the load generator's own admission control (without it rung 300 looks BETTER than it is); `min` = physics, `med−min` = queue; s0.md's table format is now load-bearing (ritual parses it; pipe-split not whitespace-split — the `login (PBKDF2)` cell); weapon 19 must `wan.sh off` before its verdict or a failure poisons every later weapon. **77 tests green, gauntlet 19/19** (S12 weapon: checkout + idempotent replay at 300ms RTT byte-identical, 1 owner, public map answers in ms; TOKEN surviving both restarts quietly re-proves S8 DB sessions). Recording plan `stations/s12.md` (4 commits: A=ocean measured, B=decision discipline, C=closing ritual, D=last ledger) |
| (prior) M11 | see `stations/s11.md` + M11 section below — noisy neighbors: attribution → budgets → extraction; B's p99 18.6→964.7 (52×)→42.5ms; 41,044 shed @571/s; ADR 0001 |
| (prior) M10 | see `stations/s10.md` + M10 section below — cache-aside numbers: 477x/99.80%/28.8->5.2ms; burn 30.5s->28.8ms; herd 64->2; coda 32.6s->0.4s (floor-gated fills) |
| Next milestone | **NONE — the course is complete.** S0–S12 all built, tagged, and green (`git tag \| grep -c '^s'` → 13). Remaining work is recording, not building. If a re-record needs a fresh arena: `docker compose down -v && up -d --build && ./gradlew seed` (replica re-clones itself; MEGACORP/tenant residue clears). Do not add stations unprompted |
| Git | tags s0–s12, verified linear (s3=fb8bb8e, s4=a73c688 by archaeology; s7 reconstructed; s9 re-pointed once). M12 = 4 commits, tag `s12` on the last. TEMP artifacts only in s7.md/s8.md appendices (S9–S11 break states are real commits; S11 extraction and S12's ocean are lab OPERATIONS, not tree states — `tenant.route.*` absent and db.url direct in the final tree) |
| Compose stack | postgres (primary, explicit WAL knobs) + **postgres-replica (streaming, host :5433, first-boot basebackup — old volumes need down -v)** + **redis (:6379, maxmemory+lru stated)** + **postgres-tenant-a (:5434, empty landing zone for extraction)** + payment-sim + partner-sink + **nginx (:8080, the only front door) + app-blue + app-green (no published ports)**; profile `obs` adds prometheus (:9092, scrapes BOTH replicas directly) + grafana (:3001); profile `wan` adds **toxiproxy (S12, no host ports — labs/s12/wan.sh drives it via exec; idle unless the lab runs)**; V10 catalog (full_name GONE — first_name/last_name NOT NULL); both replicas run sweeper+outbox worker (SKIP LOCKED makes that safe); k6 service takes K6_SCRIPT env (baseline.js default / deploy.js). DB may carry 1M synthetic customers from labs/s7/inflate.sh (reset = down -v + seed + inflate; NOTE: any down -v re-clones the replica automatically). config: reads.route=ryw + db.replica-url + cache.url + cache.ttl-seconds=30 in both properties files; tenant.route.* normally ABSENT (labs append it); tenant.max-rps default 250. Host quirks: 3000 squatted → grafana 3001 |
| Baseline numbers | **THE CLOSING RITUAL (S12, official final numbers)** — 2m untouched baseline.js vs the S0 table: booking p95 116→**121.47ms (×1.05)**, availability med 9.6→**2.57ms**/p95 15.69, login p95 54.6 (p99 improved 58.7→56.0), list p95 4.46 (×1.78), detail p95 8.27 (×2.02), **0 failures**, 570 bookings (S0: 601 — arena wear). Full delta table + per-line explanations in s12.md; WAN rung table in s12.md/labs/s12. Earlier numbers preserved per station |
| Engagement layer | `SCOREBOARD.md` (road map ALL GREEN, S8 boss slain, rows S0–S12 + design-review lines — the road-paragraph now closes "The road is walked") and `labs/gauntlet/gauntlet.sh` (**19 weapons, verified 19/19**; S9 time-travel + S10 poisoned-refill toggle lag via labs/s9/lag.sh; S11 noisy-neighbor fires a 1,400-req stampede (~15s); **S12 ocean crossing takes ~90s and restarts BOTH app replicas twice via wan.sh — never run the gauntlet mid-deploy or mid-k6-window**; S5 ~35s waits, S7 rolling restart ~40s, S8 stampede needs labs/s8; a fresh replica lacks metric series). Mermaid diagrams in README, docs/api.md, labs/s3, labs/s4, SCOREBOARD, and the recording plans |

**The project in one paragraph.** Event-ticketing backend for a system-design course:
Java 21, Javalin 6, JDBI 3 + HikariCP, Flyway, PostgreSQL 16, Gradle (Kotlin DSL),
JUnit 5 + Testcontainers, k6, Docker Compose. **Framework-free is a hard rule**: no
Spring, no DI container, no ORM, no codegen — all wiring is manual in
`bootstrap/CompositionRoot.java` (config → pool → migrations → JDBI → repositories →
services → controllers). **Transactions are owned by the service layer**; repositories
take a `Handle` and only run SQL — never break this. Config comes from a properties
file (`config/application.properties` by default, path as first program arg; compose
mounts `config/docker.properties` over that path), NOT env vars. Customers log in
(PBKDF2 + DB-backed sessions since S8 — V11, hashed at rest), checkout charges the `payment-sim` gateway (a Gradle
subproject + compose container; pinned 100ms latency, decline knob) in a naive
three-step flow: txn1 claim + PENDING → sync charge → txn2 CONFIRMED/FAILED. A demo
storefront (static page in `src/main/resources/public/`, no build step) serves at `/`.
**Planted weaknesses are course fuel — do not fix outside their stations.** They are
DELIBERATELY invisible in student-facing artifacts: code comments, README, and the
leak-pinning test were scrubbed (2026-07-09). The single source of truth is the
**instructor-only registry at the bottom of `stations/s0.md`** — 9 items with code
locations, detonation recipes, and owning stations. Keep code/README/tests free of
any hint when working on milestones; update the registry when a station burns an item.
Demo login: `ada@example.com` / `demo`; k6 uses `customer1..N@example.com` / `demo`.

**File map.** `src/main/java/com/rockthecode/ticketing/` — packages `http` (controllers,
ErrorMapper, CorrelationId), `service` (EventService, BookingService + domain
exceptions), `repository` (Event/Seat/Section/Booking/Organizer), `domain` (records),
`config`, `bootstrap`, `ops` (health/ready, RequestTracker drain), `seed/SeedMain`.
Migrations in `src/main/resources/db/migration/` (V1 schema, V2 venue templates,
V3 booking integrity, V4 partners, V5 idempotency keys, V6 holds, V7 outbox+webhooks,
V8 outbox correlation_id, V9 customers split expand, V10 customers split contract,
V11 sessions, V12 payment integrity, V13 partner tenancy — never edit old ones, Flyway checksums). Packages:
`idempotency/`, `background/` (Sweeper + OutboxWorker — wired in CompositionRoot,
started ONLY by main()), `auth/BearerAuth`+`Tokens`, `db/ReadRouter` (S9 routing + RYW), `cache/CacheClient` (S10), `tenancy/` (S11: Directory/Throttle/Datasources), `metrics/` (Histogram, Metrics,
HttpMetrics, QueueGauges — hand-rolled, no Micrometer). Tests in `src/test/java/`
(BookingFlowIT, ApiV1ContractIT, IdempotencyIT, PartnerAuthIT, HoldFlowIT,
ReconciliationIT, OutboxIT, MetricsIT, MetricsTest, VenueTemplateIT, LastSeatRaceIT,
AvailabilityRepositoryIT, SessionIT, ReadReplicaIT (real streaming pair), CacheIT (real Redis),
TenantRoutingIT (two real DBs), ErrorCatalogContractTest + TestDatabase/TestPaymentSim/
Fixtures — 77 tests, all green). Load: `k6/` (baseline.js + deploy.js + onsale.js + hotread.js + neighbor.js). Infra: `nginx/nginx.conf`, `deploy.sh`
(root). Labs: `labs/s1..s11` (s7: inflate/backfill; s8: drop_event/curve/pool_math/compose.scale; s9: primary-init/lag/stale_read; s10: burn/stampede/coda; s11: make_tenant/schema_per_tenant/migrate_tenant; s12: wan.sh/toxiproxy.json — the distance knob), `labs/close`
(compare.sh = the S0 ritual, check_tags.sh = the tag archaeology), `labs/obs`
(prometheus config + grafana provisioning + dashboard json), `labs/partner-sim`,
`labs/partner-sink` (compose webhook receiver), `labs/gauntlet`.
Docs: `README.md`, `docs/api.md` (18-code catalog, enforced), `docs/security.md`,
`docs/adr/` (template + 0001 tenant isolation + 0002 multi-region — the reference
answer to the S12 student exercise), `SCOREBOARD.md`, `stations/toc.md`,
`stations/sN.md` (s0–s12 all exist), this file.
Endpoint list and config-property table live in the README — trust them.

**Commands.**

```bash
docker compose up -d --build                  # postgres + app; app healthy only when /ready passes
./gradlew seed                                # deterministic catalog (seed=42); refuses non-empty DB
./gradlew test                                # Testcontainers ITs against real Postgres
docker compose --profile load run --rm k6     # baseline (K6_DURATION=30s ... for short runs)
docker compose down -v                        # full reset
```

**Host quirks (this machine).**
- Testcontainers needs `DOCKER_API_VERSION=1.44` — already wired into the Gradle
  test task; don't remove it.
- `JAVA_HOME` points at a Java 11 (coursier); `java` on PATH is 21 (sdkman). Always
  use `./gradlew` (toolchain-pinned, seed task included); for running built binaries
  directly, `export JAVA_HOME=/home/daniel/.sdkman/candidates/java/current` first.
- Ports 5432/8080 have previously been squatted by orphaned containers from deleted
  compose projects — if `up` fails on a port bind, `docker ps` and remove the strays.

**Conventions & gotchas.**
- Non-obvious judgment calls get a `// why:` comment. Match the existing density.
- Error body is always `{code, message, traceId}` (+ `fields` on 400s); every
  response/log line carries the correlation id. Money is integer minor units. Config
  keys are kebab-case (`db.pool-size`).
- JDBI: use `executePreparedBatch("id")` (the older generated-keys method is
  deprecated); `bindList` throws on empty lists — guard call sites.
- The seed is deterministic and REFUSES a non-empty DB by design; migrations must
  keep `./gradlew seed` working on a fresh DB.
- The consumer API is versioned under `/v1` (since M3); ops routes and the
  storefront stay unversioned. New endpoints go under `/v1` and must be added to
  `docs/api.md` — new error codes too, or `ErrorCatalogContractTest` fails (codes
  must stay string literals at emit sites; the test scans the source). The prefix
  itself is enforced: `ApiV1ContractIT.everyRouteIsVersionedOrADeliberateOpsException`
  inspects the live route table; a new unversioned route must join its allowlist.
- GET /v1/events is cursor-paginated; `offset` is rejected. Anything listing events
  must follow `nextCursor`.
- Auto-memory (`~/.claude/.../memory/`) holds the two host quirks above; keep it in
  sync if they change.

---

**Definition of done (every milestone):**
1. The break is reproducible with one command (script, k6 profile, or test).
2. The branches exist behind config flags *within* the station; the preferred branch
   lands as the final state; lab-only flags are pruned before tagging.
3. Integration tests green (`./gradlew test`), including new tests for the station.
4. Baseline re-run (`docker compose --profile load run --rm k6`) with numbers captured
   into that station's `stations/sN.md`.
5. `stations/sN.md` recording plan written/updated; README updated; new dependencies
   flagged there (S0 rule).
6. Git tag `sN`.
7. The **status board** at the top of this file updated (last completed / next /
   anything a fresh session must know that changed).
8. **Gauntlet updated and green**: if the station fixed a break, its attack joins
   `labs/gauntlet/gauntlet.sh` as a weapon; the FULL gauntlet runs green on the
   final state (`./labs/gauntlet/gauntlet.sh`).
9. **Scoreboard updated**: new row in `SCOREBOARD.md` (attack / before / after with
   the recorded hero numbers), station turned green on the road map, and a "say it
   in a design review" line added.

**Engagement architecture (standing checklist — every station's sN.md gets an
"Engagement beats" block near the top):**
- **Hero number** — one before/after stat the student can replicate and repeat
  ("664 double-sells → 0"). Goes in the scoreboard row.
- **War story slot** — one REAL, public, citable incident or source per station
  (Kleppmann's write-skew doctors for S2, Hyrum's Law for S3, Stripe's idempotency
  docs for S4, the Ticketmaster 2022 on-sale meltdown reserved for S8). Never
  fabricate incidents; when in doubt cite documentation that exists because of the
  failure mode.
- **Boss-fight line** — S8's 10:00 on-sale spike is announced at S0 (road map in
  SCOREBOARD.md); every station closes with one line of progress against it
  ("it can still flatten us, but it can no longer make us sell a chair twice").
- **Gauntlet close** — end the chapter re-running every weapon collected so far;
  the growing green list is the pride mechanic, and later stations (S7 schema
  change, S9 replicas, S10 cache) are EXPECTED to re-trip old weapons — that's a
  feature, stage it.
- **Identity close** — the zoom-out sentences delivered in second person: "you can
  now say X in a design review and defend it." Identity shift, not just artifact.
- **Scale cameo** — foundations stations tell their lesson in scale vocabulary
  (S2 = coordination scope is THE scaling lever; S3 = you can't scale an API whose
  consumers break on contact) and may end with a 30-second knob-crank teaser of a
  future break (crank browse rate or PAYMENT_LATENCY_MS, point at the wobble, name
  the station that fixes it).
- **Mermaid slide asset** — at least one diagram per station showing the system
  design shape (sequence/flowchart/ER), placed in the sN.md at the segment where
  it goes on screen. Student-facing diagrams live in README/docs/labs; GitHub
  renders them.

**Standing constraints:** no Spring/DI/ORM ever; new infrastructure (Redis, nginx,
pgbouncer, toxiproxy, …) enters via docker-compose only, wired visibly; money stays
integer minor units; transaction boundaries stay in the service layer.

---

## M0 (S0) — Inheritance ✅ DONE incl. M0.5 (tag `s0` still to be created — see status board)

Built and verified: seat maps + standing sections; customer login (PBKDF2, in-memory
sessions); naive three-step checkout (claim PENDING → sync 100ms gateway charge →
settle) against the payment-sim subproject; demo storefront UI (static, no build);
single consolidated Flyway V1; file-based config; ops triad, correlation IDs, JSON
logs, graceful drain; deterministic seed (~60k seats + ~22k standing, 200 customers,
partial sales with payment rows); 11 Testcontainers ITs incl. decline, gateway-down
PENDING leak, and 401s; authenticated k6 baseline with latency-budget thresholds
(booking p95 < 100+150). Loaded fuel in place but INVISIBLE to students — all
confessing comments, the README naive-list, and the gateway-down leak test were
scrubbed; the instructor-only registry at the bottom of `stations/s0.md` tracks all
8 planted weaknesses with locations and detonation recipes. 10 ITs green.

---

## M1 (S1) — The shape of the data

**Scope:** venues become first-class and reusable; availability read-shape gets
measured against alternative models. No concurrency work — that is M2.

**Work:**
- Migration V3: `venues` table (name, city); `events.venue_name` → `events.venue_id`
  FK (expand-style: add column, backfill from distinct names, drop old — foreshadows
  S7 without dwelling). Venue seat-map *template* tables (`venue_sections`,
  `venue_rows`, `venue_seats`); per-event seat state references template seats, so two
  events at the same venue share geometry and differ only in tier assignment + status.
- Seed rewrite: ~12 venues with fixed geometries; 50 events instantiated from them.
- Read-model lab (kept inside the pinned stack): `labs/s1/` with (a) a JSONB
  "document" representation of one event's availability, (b) a pre-aggregated
  per-section counts table ("wide-column shape"), each with a load script and the
  three query cards: *is seat 14 free / whole map / counts per section*. Real
  Mongo/Cassandra optional behind a compose profile — decide at build time, flag it.
- `GET /events/{id}/availability` unchanged in shape (clients must not notice).

**Acceptance (before → after):**
- Before: `venue_name` duplicated as text; identical halls re-generated per event.
  After: `select count(*) from venues` ≈ 12; two events sharing a venue provably share
  template rows (SQL join shown in sN.md).
- Lab benchmark table exists: latency of the three questions against the three
  models, run against seeded volume (psql `\timing` or a small JMH-free harness).
- API responses byte-shape-identical for availability (golden-file diff test).

**Test & validate:** existing ITs still green (they assert behavior, not schema);
new IT: template reuse (instantiate two events from one venue, independent statuses).
k6 baseline within noise of M0 numbers.

---

## M2 (S2) — The last seat

**Scope:** make both S0 anomalies fire on demand, walk the isolation ladder, land the
minimum mechanism per anomaly.

**Work:**
- Race harness `k6/race.js`: hammers ONE event — many VUs booking from the same small
  seat pool + one standing section near capacity. Plus a JUnit concurrent IT
  (CountDownLatch, ~32 threads booking the same seat / same last standing slots).
- Config `db.isolation-level` (READ_COMMITTED | REPEATABLE_READ | SERIALIZABLE) wired
  into `BookingService` via `jdbi.inTransaction(level, ...)`; serialization failures
  (SQLState 40001) surfaced as 409 `BOOKING_CONFLICT` (with a comment: retry is the
  real answer, deferred).
- Preferred fixes, landed at the end: migration V4 adds the unique index on
  `booking_seats(seat_id)` (+ dedupe guard in case demo data has doubles); standing
  capacity closed with a targeted lock (`select ... for update` on the section row)
  — the guarded-update alternative shown in the recording plan as the diff not taken.
- Anomaly queries checked into `labs/s2/anomalies.sql` (double-sold seats; sections
  with sold > capacity).

**Acceptance (before → after):**
- Before (READ COMMITTED, no fixes): `k6/race.js` produces ≥1 double-sold seat AND
  sold > capacity on the standing section; `anomalies.sql` returns rows.
- Ladder evidence: at REPEATABLE_READ the seat double-sell disappears (serialization
  failures appear instead), the standing oversell **persists**; at SERIALIZABLE both
  disappear; throughput/error-rate per rung captured in a table.
- After (fixes landed, back at READ COMMITTED): race harness → zero rows from
  `anomalies.sql`, conflicts all clean 409s; throughput within X% of naive baseline
  (measure, expect better than SERIALIZABLE).

**Test & validate:** concurrent IT asserts no double-sell and sold ≤ capacity after
fix (run 50 iterations); ladder run scripted so it's reproducible on camera.

---

## M3 (S3) — Consumers & contracts ✅ DONE (tag `s3` to be created — see status board)

Built and verified: `/v1` prefix + `UNVERSIONED_PATH` pointer (decision: 404 with
pointer, NOT 301 — redirects hide the migration and mangle POSTs); cursor pagination
(opaque base64url keyset of `starts_at|id`, id tiebreak tested with same-timestamp
events, limit+1 hasMore, `nextCursor` always present / null on last page); offset →
helpful 400; `docs/api.md` + source-scan `ErrorCatalogContractTest` (12 codes, both
directions, ≥10 sanity floor); `labs/partner-sim/` strict-shape consumer (break
verified live: venueName rename → exit 1 with JSON path, while UI degraded silently
and k6 stayed green); `labs/s3/` drift lab (offset drifted 3/3 recorded runs, cursor
exact-once). Acceptance met: drift scripted+captured, partner-sim green then loudly
broken on a throwaway branch, all ITs on /v1, 22 green, baseline captured. Recording
plan: `stations/s3.md` (four logical commits; commit B's TEMPORARY offset code is in
the doc, not the tree).

**Scope (original):** version the API, replace offset pagination on the hot list,
formalize the error catalog, and build the consumer that the break shatters.

**Work:**
- `/v1/...` route prefix; unversioned routes 301 → `/v1` (or 404 with pointer —
  decide, document). Route table still one screen.
- Cursor pagination for `GET /v1/events`: opaque cursor (base64 of `starts_at|id`
  keyset), `limit` retained; offset params rejected with a helpful 400.
- Error catalog: enumerate every `code` the API can return in `docs/api.md`; add a
  contract test that fails if a handler emits an unlisted code.
- Partner simulator `labs/partner-sim/` (small script/client): polls events, books,
  asserts response shape strictly (this is the thing we break on purpose on a branch:
  rename a field, watch it die).
- Offset-drift demo: script that paginates with offsets while the seeder inserts →
  shows skipped/duplicated events; same run with cursors → stable.

**Acceptance (before → after):**
- Before: offset pagination demonstrably skips/duplicates under concurrent inserts.
  After: cursor pagination iterates the full catalog exactly once under the same
  insert load (scripted proof).
- Partner-sim passes against `/v1`; a deliberate field rename on a throwaway branch
  makes it fail loudly (procedure documented in s3.md, branch not merged).
- Contract test enumerates codes; all ITs updated to `/v1` and green.

---

## M4 (S4) — Retries & auth ✅ DONE (tag `s4` to be created — see status board)

Built and verified: partner tokens (V4; SHA-256 at rest with the PBKDF2-vs-SHA256
rationale in docs/security.md; 401/403 distinct; revocation via status column;
service-account customer model) and idempotency keys (V5; key claimed inside the
claim txn via ON CONFLICT DO NOTHING — the S2 unique-index move on a new invariant;
byte-identical replay from a TEXT column; waiting duplicates; 402 un-burns; gateway-
unknown holds the key). Decisions vs the original spec, documented in s4.md: V4+V5
instead of a single V5 (one migration per commit); replay-only-successes semantics
(Stripe contrast argued in §3); reconciliation and gateway-side keys DEFERRED to M5
(registry #4 demonstrated at S4 §7 but not fixed); `request_hash` computed from
canonical inputs, not the raw body. Acceptance met: before = 2 bookings + 2 charges
for 1 intent (captured, 497ms apart); after = 1 booking, 1 charge, byte-compared
replay; 16-thread concurrent-key IT (1 booking, all callers same bytes);
unauthenticated write → 401 structured; partner-sim carries its token.

**Scope (original):** idempotent booking creation + bearer-token auth for the
partner surface. Plant the in-memory-store debt deliberately.

**Work:**
- `Idempotency-Key` header on `POST /v1/events/{id}/bookings`. Migration V5:
  `idempotency_keys(key pk, request_hash, response_body jsonb, status_code,
  booking_id, created_at)`. Semantics: same key + same hash → replay stored response;
  same key + different hash → 422 `IDEMPOTENCY_KEY_REUSE`; concurrent same key →
  exactly one booking (unique key insert inside the booking transaction — callback to
  the service-owned boundary).
- Config flag `idempotency.store = db | memory` — memory is a plain HashMap, correct
  on one instance, and is the debt M8 collects. Default db; flag stays (this one is
  cross-station on purpose).
- Auth: `partners` table + hashed static bearer tokens; write endpoints require
  `Authorization: Bearer`; reads stay public. 401/403 join the error catalog.
  Threat-model checklist in `docs/security.md` (token storage, rotation, logging —
  what we do / defer).
- Retry break demo: partner-sim gains a client timeout + retry; crank payment-sim's
  `PAYMENT_LATENCY_MS` above that timeout → the retry creates a SECOND booking and a
  SECOND charge for one intent — two SUCCEEDED rows in `payments`, money taken twice
  (S0 planted this; M4 collects it).
- Reconciliation variant (deliberate S0 gap — registry item #4 in s0.md):
  when OUR `payment.timeout-ms` fires but the gateway completes the charge afterwards,
  money is taken with no confirmed booking and no payments row — only the gateway
  knows. Demonstrate with payment-sim logs vs. our DB; the full fix (reconciliation /
  gateway-side idempotency keys) is scoped here or deferred to M5 — decide at build.

**Acceptance (before → after):**
- Before: timeout-retry demo creates 2 bookings + 2 charges for 1 intent (SQL shows
  both payment rows). After: same demo → 1 booking, 1 charge, retry receives the
  identical stored response (byte-compared).
- Concurrent same-key IT: 16 threads, one booking row, 15 replays.
- Unauthenticated write → 401 with structured body; partner-sim carries its token.

---

## M5 (S5) — Deferred work ✅ DONE (tag `s5` to be created — see status board)

Built and verified per the acceptance criteria, with decisions documented in s5.md:
reconciliation INCLUDED (a sweeper that expires PENDING money without asking the
gateway would be wrong-by-design; payment-sim grew a charge ledger + lookup);
V6+V7 as two migrations (one per commit); NO webhooks.mode/sweeper.enabled flags in
the final tree (the inline branch is TEMP code in s5.md's appendix; "sweeper off"
for demos = the mid-station commit); outbox rows are per-destination with lease-based
claims (at-least-once + consumer dedup by X-Webhook-Delivery); hold-confirm is
naturally idempotent via the hold id (no Idempotency-Key needed). Acceptance
evidence recorded in s5.md: inline p95 2.99s/dead-sink 500s vs outbox 123.7ms/
zero-lost restart; abandonment storm swept ≤6s; hold→confirm/expiry/two-holds/outbox
ITs all green.

**Scope (original):** the async pillar. Formalize S0's accidental proto-holds (PENDING bookings
that leak seats) into real holds with TTL + sweeper; add outbox-driven webhooks.
The leak break already exists in production shape: stop payment-sim under load and
count stuck PENDING bookings (registry item #5 in s0.md; its pinning test was scrubbed
from student-visible code — this station reintroduces coverage with the FIXED
expectations: expiry + reclamation).

**Work:**
- Migration V6: `holds(id, event_id, expires_at, status, created_at)` +
  `hold_seats(hold_id, seat_id)` + `hold_standing(hold_id, section_id, quantity)`;
  `outbox(id, event_type, payload jsonb, status, attempts, next_attempt_at,
  created_at)`; `partner_webhooks(partner_id, url, secret)`.
- Endpoints: `POST /v1/events/{id}/holds` (TTL 5min, availability now counts holds),
  `POST /v1/holds/{id}/confirm` → booking (consumes hold atomically),
  `DELETE /v1/holds/{id}`.
- Hold expiry sweeper: a visible scheduled virtual thread built in CompositionRoot
  (interval + batch size in config). No quartz, no magic.
- Webhook delivery: `booking.created` events written to outbox **in the booking
  transaction**; a worker thread polls, POSTs (HMAC signature), backs off
  exponentially, marks delivered/dead. `labs/partner-sink/` compose service (tiny
  HTTP receiver with toggleable latency/failure) to receive them.
- Break flags (station-local, pruned after): `webhooks.mode = inline | outbox`
  (inline = POST inside the booking txn); `holds.sweeper.enabled = false` for the
  leak demo.

**Acceptance (before → after):**
- Webhooks — before (inline): with sink at +2s latency, booking p95 degrades to ≥2s
  (k6 evidence); with sink down, bookings FAIL. After (outbox): booking p95 back at
  baseline with sink slow or down; queued events drain when sink recovers; zero lost
  events across an app restart mid-backlog (kill + restart demo).
- Holds — before (sweeper off): script abandons holds until a small event can never
  sell out (availability shows 0 but seats unsold). After: abandoned holds released
  within TTL + sweep interval; event sells out.
- ITs: hold→confirm happy path; confirm-after-expiry → 409; two holds can't cover the
  same seat; outbox delivery survives sink 500s (retries then succeeds).

---

## M6 (S6) — Flying blind → instrumented ✅ DONE (tag `s6` to be created — see status board)

Built and verified; decisions vs the original spec, documented in s6.md: hand-rolled
metrics chosen over micrometer (decide-at-build resolved: the mechanism IS the lesson;
Micrometer/OTel named as the production door), NO new dependency and NO new config
keys; DB-derived gauges refreshed on the sweeper's tick, never at scrape time
(/metrics reads memory only — dashboard stays alive under pool starvation); trace
propagation via V8 outbox.correlation_id (stored with the intent — 'context that
must survive a queue is stored in the queue'), not OTel; bucket ladder CALIBRATED
to the workload after the captured miscalibration incident (first ladder read p95
242.5ms vs k6's 116.4 — kept as the station's war story + student exercise 5).
Acceptance met: dashboard answers rate/p95/errors/outbox depth+age at a glance
during a k6 run (incident drill recorded: 436 pending/oldest 87s, booking p95 flat
116ms); the S5 question answered in 0.604s via find_webhook.sh; overhead within
noise (116.39 vs 114.9ms). Grafana on :3001 (host 3000 squatted), Prometheus :9092.

**Scope (original):** RED metrics + one trace that crosses the async boundary. Answer the two
questions S5 made unanswerable.

**Work:**
- Metrics: micrometer-core + Prometheus registry (dependency — flag it) OR hand-rolled
  histogram/counters + `/metrics` text endpoint (more on-theme; decide at build,
  document why). Per-route rate/errors/duration, pool gauges (Hikari), outbox depth &
  age, hold count, sweeper lag.
- Compose profile `obs`: Prometheus + Grafana with one provisioned dashboard (RED top
  row, saturation row, async row).
- Trace propagation: correlation id already exists — carry it into outbox payloads,
  worker MDC, webhook `X-Correlation-Id` header, partner-sink logs. One id now follows
  request → txn → outbox → worker → partner. (Full OTel deferred; noted as the
  production-grade door.)
- Scripted incident for the recording: sink degraded, outbox backing up — panel shows
  it; logs grep by correlation id answers "where is webhook X?".

**Acceptance (before → after):**
- Before: "is the outbox healthy?" requires psql. After: dashboard answers rate,
  p95/p99 per route, error %, outbox depth/age at a glance during a k6 run.
- The S5 question — "booking N succeeded but the webhook never arrived, why?" — is
  answerable in <2 minutes using dashboard + one grep, demonstrated as a drill.
- Metrics overhead measured: baseline k6 delta within noise.

---

## M7 (S7) — Change without downtime ✅ DONE (tag `s7` to be created — see status board)

Built and verified; decisions vs the original spec, documented in s7.md: NAMED
replicas app-blue/app-green instead of --scale (stable DNS for nginx upstreams +
prometheus targets; deploy.sh replaces them one at a time and reloads nginx to
re-resolve); migrations stayed at boot (safe ONLY under expand/contract discipline
— named on camera); V9/V10 instead of the spec's V7/V8 (numbering moved on);
reader-swap keeps the API's fullName (derived on the Customer record) so
AuthController/partner-sim/storefront are untouched; the customers table has no
runtime writers, so dual-write protects the seed path and is argued for the
general case (stated honestly in s7.md §4); rollback rehearsal executed live.
Acceptance met: naive = 10.9s outage + 715 failed captured; preferred cycle =
zero failed across 5 deploys + 78s/1M-row online backfill, booking p99 bounded
at 227ms (<250 budget); rollback mid-cycle green; ITs updated to the contracted
schema (61 green); expand-window dual-write state preserved as s7.md appendix B
(commit B) rather than a permanent test — the final tree asserts the contract.

**Scope (original):** one real breaking schema change executed twice: naively (measured outage)
and expand-contract (zero dropped requests). Minimal multi-instance serving arrives
here as enabling infra.

**Work:**
- The change: split `customers.full_name` into `first_name` + `last_name` (with
  backfill and a NOT NULL contract) — genuinely breaking for the old readers/writers.
  (Re-picked: the original candidate, extracting a customers table, has existed since
  S0's checkout.)
- Enabling infra: nginx in compose + `app` scaled to 2 replicas; health-gated
  rolling restart script (`deploy.sh`: start new, wait ready, drain old — uses the
  S0 graceful shutdown for its payoff moment).
- **nginx MUST use sticky sessions (`ip_hash`)** — S0's in-memory SessionStore breaks
  under round-robin, and that reveal belongs to S8, not here. Stickiness defers it.
  What M7 DOES surface: sessions are wiped by restarts, so the rolling deploy drops
  zero requests and still logs every customer out — operational success, product
  failure. Name it, show it in the storefront, leave the fix for S8.
- Naive branch (throwaway): single `ALTER TABLE`+code swap under k6 → measure the
  error/lock window (long lock simulated via added `NOT VALID`-less constraint +
  volume).
- Preferred: V7 expand (add nullable column/table + dual-write in service + backfill
  script with batches/sleep), deploy new readers, V8 contract (drop old column) —
  each step under continuous k6, rollback rehearsed at the midpoint (script).

**Acceptance (before → after):**
- Before: naive migration under load → nonzero k6 `http_req_failed` + latency spike
  (numbers captured). After: full expand→deploy→contract cycle with k6 running the
  whole time → **zero failed requests**, p99 spike bounded (state the bound).
- Rollback rehearsal: executed once mid-cycle, system returns to pre-migration
  behavior, zero failures.
- ITs updated for the new schema; dual-write covered by a test during the expand
  window (branch state), final tests assert the contracted schema.

---

## M8 (S8) — Saturation ✅ DONE (tag `s8` to be created — see status board)

Built and verified; decisions vs the original spec, documented in s8.md: sessions
externalized to the DATABASE not Redis (framework-free rule; Redis arrives at S10
with the cache); scaling curve capped at 1/2/4 honest rungs (8-core host — the
8-replica fleet exists for pool_math, which needs no CPU headroom) PLUS two
saturation pairs (1v2@500, 2v4@800) that show all three regimes; the pool-math
break is NOT a boot failure (Hikari fills lazily) — it's a silent lottery + the
operator locked out of psql, captured as such; registry #8 priced-not-fixed
(async checkout named as door); UNPLANNED: the gauntlet caught a real scale-out
bug (two reconcilers double-paying one booking) -> row lock + V12 + IT — keep
this in the recording, it is the best scene of the station. Acceptance met:
scaling table with plateau + attribution; memory-store demo (2 bookings before,
deleted after, flag pruned for good); pool collision reproduced (lottery form) +
resolved with the documented inequality; statelessness-required shown (1 login ->
10x401 before, 0 relogins after).

**Scope (original):** hot-event on-sale traffic; horizontal scaling until it stops helping;
collect the M4 in-memory debt; hit the pool-math wall.

**Work:**
- `k6/onsale.js`: spike profile — thousands of arrivals in the first minute, ALL
  targeting one newly on-sale event (seed gains a "drops at T" event or a script
  flips one event to ON_SALE at test start).
- Compose: parameterized app replicas behind nginx (from M7); Postgres
  `max_connections` deliberately set low-realistic (e.g., 100).
- Demo 1 (state): scale to 2 instances behind nginx → **login breaks live** (S0's
  in-memory SessionStore: half of every logged-in user's requests are 401 — show it
  in the storefront, it's visceral). Also flip `idempotency.store=memory` to show the
  quieter version of the same disease. Fix: externalize sessions (DB or Redis) —
  then prune the memory options for good.
- Demo 2 (scaling curve): throughput/p99 at 1→2→4→8 replicas; identify the plateau
  and attribute it (hot rows + serialization on the event's seats — use M6 dashboard).
- Demo 3 (pool math): 8 replicas × pool 16 vs max_connections=100 → connection
  errors at startup/load; resolve by right-sizing pools (visible math in config
  comments) and optionally a pgbouncer compose profile (flag the dependency; document
  transaction-pooling caveats with our explicit-transaction style).
- Name the unopened doors in s8.md: waiting room, load shedding, backpressure.

**Acceptance (before → after):**
- Scaling table exists: replicas vs throughput vs p99 vs error rate on `onsale.js`;
  shows (a) statelessness required for any gain, (b) a measured plateau that more
  replicas do not move.
- Memory-store demo: ≥1 duplicate booking before, zero after, then flag removed.
- Pool collision reproduced and resolved; final config's pool math documented
  (`replicas × pool ≤ max_connections − headroom`).

---

## M9 (S9) — Read pressure ✅ DONE (tag `s9`)

Built and verified; decisions vs the original spec, documented in s9.md:
`recovery_min_apply_delay` chosen over Toxiproxy (no new container, exact
semantics — the DB's own knob; Toxiproxy stays reserved for S12); NO new
container flagged beyond postgres-replica itself; the IT question resolved as
**both** — compose-based scripts AND a real Testcontainers streaming pair
(ReadReplicaIT: exec'd role setup, basebackup, 1200ms apply delay makes the
staleness deterministic instead of hopeful); token minted for ALL
availability-changing writes (booking + hold create/confirm/release), not just
bookings; token travels as X-Consistency-Token header (body would churn 4
DTOs); my-bookings routed too (the page a buyer opens right after paying);
sessions deliberately NOT routed (login is write-then-read); baseline.js
deliberately untouched (S12 ritual artifact — sends no tokens, so the RYW
proof lives in stale_read.sh + the IT). Acceptance met: break 20/20 stale at
5s lag (window pinned at lag) + the 0/10 lag-off trap captured; fix 0/1,000
under the same lag with tokenless reads still on the replica (5/5 stale with
token dropped, by design); primary read QPS during baseline: 100% of routed
reads (7,805) left the primary, write path 119.65ms vs 119.1 (≈ noise).

**Scope (original):** streaming replica + routed reads + read-your-writes on the critical path.

**Work:**
- Compose: `postgres-replica` (streaming replication; init scripts for primary WAL
  config + basebackup). Toxiproxy (or `recovery_min_apply_delay`) to make lag
  adjustable — flag the new container.
- App: second read-only Hikari pool + datasource routing, visible in CompositionRoot.
  Config `reads.route = primary | replica | ryw`.
- RYW mechanism: booking responses include a consistency token (primary LSN via
  `pg_current_wal_lsn()`); availability requests carrying the token are routed to
  primary unless replica `pg_last_wal_replay_lsn() ≥ token` (documented, hand-rolled,
  visible — this IS the lesson).
- Break demo: `reads.route=replica` + 5s induced lag: book a seat, immediately GET
  availability → seat still AVAILABLE (scripted, also an IT with Testcontainers
  replica if feasible; else compose-based script only — decide, document).

**Acceptance (before → after):**
- Before: booking-then-read anomaly reproducible at will; staleness window measured
  vs induced lag. After (`ryw`): anomaly never observed across 1,000 scripted
  book-then-read cycles under lag; non-critical reads still hit the replica.
- Primary read QPS during baseline k6 drops by a measured % (dashboard evidence);
  booking write path unaffected.

---

## M10 (S10) — The cache burn ✅ DONE (tag `s10`)

Built and verified; decisions vs the original spec, documented in s10.md:
Jedis over lettuce (synchronous fits virtual threads + hand-wired style);
cached the serialized RESPONSE, not objects; no lab-only flags — the burn
state (no invalidation) and herd state (no single-flight) are commits B/C
themselves; the coda fix is FLOOR-GATED fills (the spec's "or RYW-gated"
option — S9's token machinery reused; superior to fill-from-primary because
the replica stays in play); invalidation enumerated over BOTH clocks incl.
sweeper + reconciler; the stampede script needed curl --parallel-immediate +
the biggest seat map (the herd hides from process-spawn stagger — gotcha #1);
the S9 gauntlet weapon re-tripped BY DESIGN at D (floor fills made tokenless
reads fresh — its control moved below the cache, onto the replica via psql).
Acceptance met: win 477x / 99.80% / p99 28.8->5.2ms; burn 30.5s TTL-bounded
before, 28.8ms via invalidation after (409 storm: phantom 7/7 -> 0/7, DB held
0 oversells — the S2 payoff stated out loud); herd 64 -> 2 with waits
counted; coda reproduced (32.6s — worse than either layer alone) then
eliminated (0.4s); the "two correct decisions" paragraph lives in s10.md §D.

**Scope (original):** Redis cache-aside on hot reads; win first, burn second; explicit
invalidation; the replica×cache compounding demo.

**Work:**
- Redis in compose + a thin, hand-written cache client (no Spring Cache; a
  `CacheService` in the composition root; jedis/lettuce dependency — flag it).
- Cache-aside on availability + event detail, TTL config. Key scheme documented.
- Win demo: hot-read k6 → hit ratio, DB QPS drop, p99 improvement (numbers).
- Burn demo: booking path does NOT invalidate (naive branch) → availability serves
  stale "free" for up to TTL; users hammer a 409 storm on a sold-out section
  (note honestly: after M2, staleness causes conflict storms and bad UX, not
  oversell — the DB constraints hold the line; say this out loud, it's the payoff
  of "minimum mechanism").
- Stampede demo: hot key expires under load → thundering herd on Postgres (dashboard
  spike); fix with single-flight (per-key lock) + TTL jitter.
- Preferred: explicit invalidation in `BookingService` post-commit (+ hold
  create/expiry), single-flight, jitter.
- Compounding coda: cache repopulates from the lagging replica → staleness returns
  *after* correct invalidation; fix: cache fills from primary (or RYW-gated) —
  scripted demo.

**Acceptance (before → after):**
- Win: ≥X% DB read QPS reduction and availability p99 improvement on hot-read
  profile (fill in measured numbers).
- Burn: stale-free window demonstrated (bounded by TTL) before; after invalidation,
  book→availability reflects the sale in <100ms via cache (measured).
- Stampede: herd spike before, flattened after (dashboard screenshots in s10.md).
- Coda: staleness reproduced via replica-fill, then eliminated; one paragraph in
  s10.md explains why two correct decisions composed into a bug.

---

## M11 (S11) — Noisy neighbors ✅ DONE (tag `s11`)

Built and verified; decisions vs the original spec, documented in s11.md:
the acceptance criterion "B restored after migrating A to its own DB" was
HONESTLY AMENDED by measurement — on this system the interference travels
through the shared APP TIER (an 8,120-tps pgbench storm in the tenant's
schema moved B not at all, and extraction moved 91,800 commits/spike off the
shared engine while B stayed drowned under the fast-fail hammer). What
restored B is per-tenant ADMISSION CONTROL (token bucket 250 rps: B's p99
964.7 -> 42.5ms), built twice on purpose (the concurrency bulkhead shed 4 of
592/s — residency != rate — kept as the lesson). Extraction was still built
in full as the answer to EXISTENCE problems, with the runbook, closure
audit, checksums, sequence offsets, and the rehearsed rollback trap; the
final tree keeps the routing table empty (extraction = operation). The ADR
(docs/adr/0001) carries the measured cost table; migration correctness and
partner transparency met as specified.

**Scope (original):** organizers become tenants; feel the interference; migrate one tenant out;
cost the three models.

**Work:**
- Tenant plumbing: partner tokens map to organizer/tenant; per-tenant request tagging
  in logs/metrics (dashboard gains a tenant dimension).
- Interference demo: `k6/neighbor.js` — tenant A gets an on-sale spike, tenant B runs
  steady baseline; measure B's p99 before/during.
- Branches, built shallow but real: (a) shared schema (status quo) with per-tenant
  metrics; (b) schema-per-tenant for ONE migrated tenant (scripted: create schema,
  copy tenant's rows, switch routing); (c) db-per-tenant for the same tenant
  (second Postgres in compose + routing entry). Tenant→datasource routing table in
  CompositionRoot, visible.
- Cost table in s11.md: isolation, cost-per-tenant, migration effort, blast radius,
  ops burden — with the real numbers/latencies observed.

**Acceptance (before → after):**
- Before: tenant B p99 degrades ≥X% during A's spike (measured). After migrating A
  to its own DB: B's p99 restored to baseline under the same spike.
- Migration correctness: row counts + checksums match pre/post for the moved tenant;
  A's partner-sim passes unchanged (routing is transparent).
- The discriminating question ("isolation vs. cost tolerance") answered in a written
  mini-ADR with the measured table as evidence.

---

## M12 (S12) — Going global (close) ✅ DONE (tag `s12`)

Built and verified; decisions vs the original spec, documented in s12.md:
the "k6 booking profile against each" rung is the S0-identical baseline.js
at 60s per rung (the profile that must never change is also the fairest
probe); rungs justified by public inter-region RTT data (~70 Atlantic /
~150 Virginia–Tokyo / ~300 antipodal); entering/leaving the ocean is an
OPERATION (db.url swap + restart), the rung itself a live toxic. FOUND, not
planned: the three-regime structure — physics (+50ms: a measured ~19 RTTs
per checkout), physics×queueing (+150ms: min on the floor, median 1.9s past
it — S8 pool math at distance), and failure (+300ms: 1.07% hard 500s from
Hikari acquire timeout, `active=10 waiting=42`). Acceptance met: rung table
captured as data; delta report generated by compare.sh (S0 column parsed
from s0.md at runtime) and pasted into s12.md with every regression
explained (booking ×1.05 priced item-by-item; availability med ×0.27 vs
tail ×1.15; small-number ratios called out); ADR template + reference 0002
exist with the student-writes-first discipline; 13 tags, and check_tags.sh
ran the FULL sweep (all 13 tags' suites green in throwaway worktrees).
Course closed: gauntlet 19/19, scoreboard all green, "The road is walked."
UNPLANNED (keep in the recording — s12.md gotcha 8): the final gauntlet run
drew blood on S3's strict consumer — `labs/s8/drop_event.sh` had always
built THE DROP on a BORROWED catalog tier (the make_tenant.sh disease,
never fixed at its birthplace), so the drop's seats priced from a tier the
event detail never publishes; latent since S8 because the S3 weapon
targets randomly. Diagnosed with S11's closure-audit query, remediated
S11-style (10 drop generations minted owned 'DROP GA' tiers, repointed,
cache purged), fixed at source. Three stations' lessons closed a fourth's
bug on the final day — the gauntlet working as designed.

**Scope (original):** no second region gets built. One physics lab, one final ADR,
one closing ritual.

**Work (original):**
- Toxiproxy between app and Postgres (compose profile); script injects 50/150/300ms
  to simulate cross-region DB writes; k6 booking profile against each.
- `docs/adr/template.md` + the final exercise: student writes the multi-region ADR
  (latency / residency / consistency-cost axes, callbacks to M9–M11). My reference
  ADR written after theirs.
- Closing ritual tooling: `labs/close/compare.sh` — runs the **untouched**
  `k6/baseline.js` against the final stack and prints a side-by-side vs the S0
  numbers recorded in s0.md.

**Acceptance:**
- Latency lab: booking p99 at +0/50/150/300ms captured in a table — the "why you
  can't just write to two regions" argument as data.
- Baseline delta report generated and pasted into s12.md; every regression vs S0
  explained (there will be some — e.g., auth adds a hop; honesty required).
- Final ADR exists; course closes with tags `s0`…`s12` all green:
  `git tag | grep -c '^s'` → 13, and `./gradlew test` passes on every tag (spot-check
  script).

---

## Cross-cutting backlog (attach to the nearest milestone, don't pre-build)

- Serialization-failure retry policy → revisit in M8 when contention makes it hot.
- `X-Correlation-Id` → consider W3C `traceparent` when/if OTel lands (M6 door).
- Seed versioning: each migration-bearing milestone must keep `./gradlew seed`
  working on a fresh DB **and** document whether old seeded DBs need reset.
- Every milestone ends by asking: did this station's flags get pruned? Is the
  route table still one screen? Is CompositionRoot still readable top-to-bottom?
