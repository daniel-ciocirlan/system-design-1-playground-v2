# S0 dry-run transcript — teacher walkthrough + Daniel's responses

Format: live station walkthrough, one chunk at a time. Teacher teaches → Daniel runs
commands / reads code / answers → continue. Captured verbatim for later incorporation
into `stations/s0.md`.

---

## Exchange 1 — cold open

**Teacher:**

Welcome. This repo is a **ticketing backend** — the kind of system that sells seats
for concerts: events, venues with seated sections and standing areas, checkout, real
money moving through a payment gateway. We've built it as a competent MVP, and over
this course the business will keep growing — bigger on-sales, partners integrating
against our API, more traffic than one machine can take — and the system will grow
with it, requirement by requirement, the way real systems do. No slides-first:
everything I claim, we'll run and measure on your machine.

The shape of what you cloned:

- **One Java 21 service** (Javalin, no Spring — you'll see why that matters in a
  minute), **one Postgres**, and a **payment gateway simulator** — all wired in
  `docker-compose.yml`.
- Code layout: `http/` (controllers), `service/` (business rules), `repository/`
  (hand-written SQL), `domain/` (records), `bootstrap/` (wiring), `ops/`
  (health/shutdown).
- There's also a tiny web storefront — one static HTML file — so you can click
  through the product instead of just curling it.

**Your turn.** From the repo root:

```bash
docker compose up -d --build     # postgres + payment-sim + app
./gradlew seed                   # deterministic catalog: events, venues, ~47k seats, 25 customers
```

Then open http://localhost:8080 and *buy a ticket*: log in as `ada@example.com` /
`demo`, pick an event, choose two seats, hit **Pay now**, check **My tickets**.
Then look at the logs (`docker compose logs app --tail 20`) — notice it's JSON, and
notice it knows which request it belongs to. And one taste of the API:
`curl -s "localhost:8080/events?limit=3" | jq`.

**Daniel:** ran it. Reported the two log lines (login + `booking confirmed:
bookingId=6685, customerId=1, eventId=28, seats=[31653, 31654], standing=[],
totalMinorUnits=25200`, each with a correlationId) and the `/events?limit=3`
response (3 items, `X-Correlation-Id` header echoed, `venueName` as a string,
limit/offset envelope).

---

## Exchange 2 — the domain: read the schema, not a diagram

**Teacher:** Read Daniel's own output back to him:

- **`totalMinorUnits=25200`** — money is integer minor units; no floating point
  near money, ever.
- **correlationId on every log line** + `X-Correlation-Id` echoed in the response —
  one id per request, the difference between grepping and guessing.
- **The booking line was logged by `BookingService`**, not the controller — and
  after commit: a booking is only news once it's durable.
- Park this: `venueName` is a plain string on the event. It becomes interesting later.

Then: start where you should start in any service you inherit — **the schema, not
the code**. Open `V1__baseline_schema.sql`, read top to bottom, hunting for:

1. Table order = the story; FKs only point backwards
   (organizers/customers → events → pricing_tiers → sections → seat_rows → seats →
   bookings → booking_seats/standing_tickets → payments).
2. Sections have a `kind` (SEATED vs STANDING); `chk_sections_kind_shape` makes
   invalid shapes *unrepresentable in the schema*.
3. The lifecycle comment above `bookings` (PENDING → CONFIRMED/FAILED); `payments`
   is one row per charge **attempt** — that word is load-bearing.
4. Indexes read like a list of the app's queries (`seats(event_id, status)`,
   `booking_seats(seat_id)`).

Then prove the purchase is just rows: two psql queries joining bookings→payments
and seats→booking_seats for booking 6685 (expect CONFIRMED + SUCCEEDED 25200,
seats 31653/31654 SOLD).

**Question:** two seats + one standing ticket in one booking — how many rows in
which tables?

**Daniel:** "one row in bookings, 2 rows in booking_seats, 1 row in standing_tickets"

---

## Exchange 3 — architecture: three layers and a composition root

**Teacher:** Correct — plus **one row in `payments`** (the booking is charged once,
as one amount; a retried charge means *two* payment rows for one booking — a schema
that records attempts can answer "what did the gateway do?" months later).

Then the layering law:

```
http/        controllers — parse, validate, serialize. NO business logic.
service/     business rules — and they OWN the transaction boundaries.
repository/  hand-written SQL — run against a database Handle they are GIVEN.
domain/      plain records: entities and read models.
bootstrap/   CompositionRoot — the ONE place the object graph is wired, by hand.
ops/         health, readiness, request draining.
```

No Spring, no DI container — so the pool, the transaction, and the wiring stay
visible as plain lines of code.

**Your turn:** read `bootstrap/CompositionRoot.create()` top to bottom —
construction order IS the dependency graph (config → pool → migrations → JDBI →
repositories → services → controllers); ~40 lines; find the Hikari pool size (that
number will matter later). Skim `App.buildServer()` — all routes on one screen.

**Question:** who decides when a transaction begins and ends, and how does a
repository get a connection?

**Daniel:** "the repo gets its hands on a connection from EventService which needs
the jdbi which is instantiated with the HikariCP. The jdbi allows creating a
transaction, so the service layer creates the transaction, and the repo just runs
the queries inside it."

---

## Exchange 4 — one request end to end: the read path

**Teacher:** Confirmed, chiseled into the rule: **transaction boundaries live in
the service layer** — services open/commit/rollback, repositories are handed a
Handle and never open their own. This rule is what later gives "claim atomically"
and "key in the same txn as the claim" exactly one place to live.

**Your turn:** ride `GET /events/{id}/availability` through the four hops:
`App.buildServer()` route → `EventController.availability()` (three lines) →
`EventService.getAvailability()` (one handle per request, the fold, standing
remaining = capacity − sold clamped at 0 — noted, not explained) →
`SeatRepository.availabilityRows()` (SQL right there, hand-written mapper).

Then measure:

```bash
curl -s -o /dev/null -w 'availability: %{time_total}s  %{size_download} bytes\n' localhost:8080/events/1/availability
curl -s -o /dev/null -w 'event detail: %{time_total}s  %{size_download} bytes\n' localhost:8080/events/1
```

**Question:** the availability endpoint returns the **entire seat map** — why does
the client need that, and what's the cost we accepted?

**Daniel:** "the client needs the full map to display it to the user, for them to
select their seats in the UI. The cost is size and (by consequence) time."

---

## Exchange 5 — the write path, design-first

**Teacher:** Sharpened: the booking API takes **seat ids** — the map is the only
place a client can learn them. The cost is real: biggest payload, slowest read,
hit repeatedly by every browsing user. Accepted with open eyes; filed next to
`venueName`.

Then the co-authoring beat — design checkout before seeing it. Requirements: check
ON_SALE/AVAILABLE/standing room; mark SOLD + create booking; charge gateway
(~100ms external call); settle CONFIRMED or FAILED+release.

**Question:** where do the transaction boundaries go? One txn? Two? More? Where
does the gateway call sit? What does your arrangement cost?

**Daniel:** "the check is one transaction, the marking of 'sold' is transaction 2,
charging is outside any transaction, and the confirmation is transaction 3. the
cost is many transactions and possible conflicts while 2 people try to book the
same seat."

---

## Exchange 6 — the write path, the real shape + decline demo

**Teacher:** Charge outside any transaction — exactly right, the most important
call. But check in txn 1 / mark-sold in txn 2 is the classic trap: between them
the world changes; two customers both pass the check. **A check is only worth
anything in the same transaction as the write it protects.** The fix for the
conflict danger is *fewer* boundaries, not more.

The actual shape — three steps, two transactions:

1. **Txn 1 — the claim:** checks + mark SOLD + insert PENDING booking with lines. Commit.
2. **The charge:** gateway call, no transaction open, thread waits.
3. **Txn 2 — the settle:** success → CONFIRMED; decline → FAILED + release.

Why outside: every transaction holds a pooled connection (pool of 10, seen in
CompositionRoot); holding it through a 100ms external call would let a burst of
checkouts eat the pool and queue every cheap read behind them. **Never hold a
database connection while waiting on someone else's computer.** Price: PENDING is
a real state in the database, and a decline must explicitly undo the claim.

**Your turn:** read `BookingService.book()` against the three steps — find the
check-phase status mapping (400/404/409/402), the `// why:` at the charge call,
and where the confirmed log fires relative to commit. Then the decline demo:
`PAYMENT_DECLINE_RATE: "1.0"` in compose, `docker compose up -d payment-sim`, buy
a seat → declined; forensics via psql (last 3 bookings + payments), check the
seat; then knob back to 0.0.

**Questions:** (a) what state is the seat in after the decline? (b) why keep the
FAILED booking row + DECLINED payment row forever?

**Daniel:** "so the booking looks FAILED and the payment DECLINED, and the seat
looks available (seat map looks okay, the db query by failed booking id shows no
seats taken)"

*(side task issued: capture the whole dry-run per station in md files — this file;
new file per station.)*

---

## Exchange 7 — operational quality (four demos)

**Teacher:** Confirmed the decline forensics — and named the detail Daniel dug up:
FAILED bookings keep **no seat lines** (the settle txn deletes them); the row +
DECLINED payment stay forever as **evidence** ("you declined me but my bank shows
a charge" — the FAILED booking is our side of the ledger).

Then four ops demos:
1. **Fail-fast config** — strip `db.url` + `db.user`, `./gradlew run
   --args="/tmp/broken.properties"`, watch collect-then-die in `AppConfig.load()`.
2. **Liveness vs readiness** — predict first, then stop postgres: `/health` vs
   `/ready`; compose healthcheck is `/ready`, so "up" means "can reach the DB."
3. **Graceful shutdown** — `docker compose stop app`, read the drain sequence,
   find the ~15 lines in `App.shutdown()`.
4. **Error contract** — `/events/999999` → `{code, message, traceId}`; ErrorMapper
   is the whole contract in one file.

**Daniel:** "with postgres on: health ok, ready ok; with postgres off: health ok,
ready failed." Pasted shutdown logs (Jetty stop → Javalin stopped → http server
stopped → Hikari shutdown → pool closed → shutdown complete, all on
`shutdown-hook` thread).

**Teacher's read-back:** shutdown is construction **reversed** (server before
pool — stop taking work, then release what work depends on); his `--tail 8`
cut off the "draining N in-flight" lines (quiet with zero traffic — the counter
earns its keep at S7). Health/ready disagree *on purpose*: `/health` answers the
orchestrator ("don't restart me"), `/ready` answers the load balancer ("don't
send traffic"); conflating them turns a DB outage into a restart storm.

---

## Exchange 8 — tests + baseline (launched)

**Teacher:** Two trust segments. Tests: `BookingFlowIT` — real Postgres 16 via
Testcontainers (never H2: the SQL under test must be the SQL production runs),
real HTTP through `CompositionRoot.create()` + `App.buildServer()` on a random
port, assertions **in the database**. Then k6 baseline: browse @20 rps + book
@5 rps, 25 authenticated customers, 409s counted as `booking_conflict` not
failures. Question posed: why is a booking 409 explicitly not a failure?

---

## Exchange 9 — tests green, baseline running

Tests went green after upgrading Testcontainers to 2.0.5
(`org.testcontainers:testcontainers-postgresql`) — fix pushed on a branch.
Daniel is running the k6 baseline.

---

## Exchange 10 — Daniel's baseline numbers + the read-back + closing

**Daniel's run:** 8,431 reqs, 70.0/s, 0.00% failed, 601 bookings, all
thresholds green. p95s: create_booking 113.25ms (med 109.15), availability
8.15ms, event_detail 2.76ms, list_events 2.95ms, login 13.7ms. No
booking_conflict metric (zero 409s).

**Teacher's read-back (taught on HIS numbers):**
- 601 bookings = 5/s × 120s, deterministic — same on every machine; that's what
  makes baselines comparable.
- Budget read on his hardware: 113ms p95 − 100ms pinned gateway = **~13ms us**
  (recording machine: ~16ms).
- The most divergent number across machines is **login** (his 13.7ms vs
  official 49.8ms p95) — PBKDF2 is the one CPU-bound endpoint; everything else
  is I/O+SQL. A baseline teaches you which paths are CPU vs I/O for free.
- availability = slowest read, 4–5× other reads — the full-seat-map decision,
  now priced.
- Zero 409s expected: random seats from ~47k pool at 5/s ≈ no collisions.
  **"Contention needs focus, not volume."**

**Closing beats delivered:** non-goals list (each absence a future chapter);
boss fight announced (S8 on-sale, "not for the reason you think"); identity
close (trace any endpoint, own the txn boundaries, replayable measurement);
zoom-out card.

**Pending from Daniel:** the 409-not-a-failure answer + overall S0 station
feedback (→ s0-feedback.md).

---

## Exchange 11 — the 409 answer + station verdict (transcript closed)

**Daniel:** "a 409 is not a failure, it's a report to the user that an invalid
state was rejected. so the script logs it as a booking conflict, not a failure
of the system"

**Teacher's sharpening:** a booking 409 is the system **succeeding** — the
promise is "never sell the same seat twice," so the rejection IS the feature.
Counting 409s against the error budget punishes correctness and quietly
incentivizes the two bad exits: sell the seat twice wearing a 201, or lie about
availability. The real failures: 5xx — and worst, a success response for an
already-sold seat (the disaster that looks like health). "Classify status codes
into 'system broken' vs 'system protecting an invariant'."

**Daniel's station verdict:** good ~30-minute demo; took him ~1 hour going
slowly (excluding the environment detour). "Lands well as the 'familiarizing
with the codebase' lesson." → s0-feedback.md

*Transcript closed. S1 continues in s1-dryrun.md.*
