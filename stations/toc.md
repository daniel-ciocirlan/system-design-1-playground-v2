# Course spine — stations S0–S12

One artifact, twelve upgrades. Every station is compressed to:
**requirement → the break → branches → preferred-in-context → what it seeds.**

**Taxonomy.** *Resolved*: the industry has an answer; teach the minimum mechanism that
closes the problem. *Contested*: only trade-offs; teach the discriminating question.
*Temporal*: the answer is "it was right until it wasn't"; teach the door closing.

**Per-station workflow (the reps).** I send the requirement and outline the branches;
the student implements their chosen branch in code; then I build the preferred
solution and motivate it against theirs. Predict-first is universal: before every
break, the student writes down what they think will happen, then we run it.

**Repo mechanics.** One git tag per station (`s0`…`s12`); each `stations/sN.md` is
that chapter's recording plan. Config-flag branches live only *within* a station's
lab and are pruned once the preferred branch lands — we keep the decision, not the
alternatives. The k6 baseline script is never modified, only re-run: it is the
measurement backbone every station reports against.

*(Numbering note: relative to the original draft, a new S5 — Deferred work — is
inserted; former S5–S11 become S6–S12.)*

---

## S0 — Inheritance

Working booking backend: list/view/book, seat maps (sections → rows → seats) plus
standing sections, one Postgres, naive check-then-write booking, ops triad, JSON
logs, k6 baseline. **The naivety is loaded fuel**, all of it named in code comments:
the seat double-sell (`booking_seats.seat_id` deliberately not unique), the standing
oversell (deliberately no capacity guard), and the deliberate *absence* of holds.
No break yet — S0 exists to be understood, measured, and later broken.
**Seeds:** everything.

## S1 — The shape of the data (contested)

**Req:** venues become first-class and reusable — a seat map defined once, used by
many events — and availability must answer different questions cheaply.
**Break:** *not* concurrency (that is S2's, exclusively). The break is expressiveness
and read shape: venue-as-a-string duplicates seat maps per event, and the S0 numbers
already show `availability` as the slowest path — the full-seat-map payload was a
decision, and decisions have prices.
**Branches:** model availability three ways — normalized / document / wide-column —
each anchored on the question it answers cheaply: "is seat 14 free?" / "give me the
whole map" / "counts per section." Shallow labs; the goal is feel, not fluency.
**Preferred-in-context:** normalized relational — the domain is relational and
write-correctness dominates — with the explicit conditions under which document
(map-shaped reads dominate, low write contention) or wide-column (massive fan-out
counts) would win.
**Seeds:** the read-then-write race, named but not solved. Booking as immutable fact,
availability as a derived view — S5's outbox and S9's read models both cash this in.

## S2 — The last seat (resolved)

**Req:** sell out cleanly. **Predict first:** where does concurrent booking break?
**Break:** concurrent k6 against one hot event. Two anomalies fire on the same
endpoint: a seat sold twice (two blind updates, same row) and a standing section
oversold past capacity (both transactions count, both insert — write skew). Same
code, different anomaly classes.
**Branches:** the isolation ladder as a config flag — READ COMMITTED → REPEATABLE
READ → SERIALIZABLE — measuring which anomaly vanishes at which rung (RR kills the
seat double-sell via serialization failure; the standing oversell *survives* until
SERIALIZABLE). Then explicit locking (`SELECT … FOR UPDATE`), guarded updates, and
constraints as concurrency tools: the one-line unique index on
`booking_seats.seat_id` closes the double-sell at *any* isolation level.
**Preferred:** the minimum mechanism per anomaly — the constraint for seats, a
targeted lock or guarded update for capacity. Not serializable-everywhere; the
throughput numbers show why.
**Seeds:** correctness is handled; consumers arrive. And a product question is left
open: buyers want time to decide — a held seat is a fact with a deadline (S5).

## S3 — Consumers & contracts (resolved)

**Req:** a web client + a partner integration. **Break:** an ad-hoc response change
shatters a consumer (lab: break it on purpose). **Branches:** versioning strategy,
pagination shape, error semantics. **Preferred-in-context:** explicit versioning +
cursor pagination, with the "API is forever" stakes felt.
**Seeds:** the partner will retry on timeout.

## S4 — Retries & auth (resolved, compressed)

**Req:** reliable partner writes + real authn/z. **Break:** a timed-out retry
double-books. **Branches:** idempotency-key placement (applied callback to S1's
immutable fact) — and *where the key store lives*: an in-memory map is the tempting
branch, and it works… on one instance. Sessions vs. tokens for the two consumer
types. **Preferred:** idempotency keys on create, persisted next to the booking;
tokens for the partner, with a threat-model lab pass.
**Seeds:** the partner also wants to be *told* things — outbound delivery is coming.
And if anyone chose the in-memory key store, S8 will collect the debt.

## S5 — Deferred work (resolved) *(new)*

**Req:** two at once. Buyers get a 5-minute hold before confirming — the mechanic S0
deliberately withheld, delivered at last. Partners get webhook notifications when
bookings land.
**Break, twice:** (1) the webhook is sent inside the booking transaction — booking
p99 is now coupled to a third party's latency, and bookings *fail* when the
partner's endpoint is down; (2) holds expire via an inline "is it stale?" check —
abandoned holds leak, and a hot event can no longer sell out.
**Branches:** for delivery — synchronous call vs. job table vs. queue; for expiry —
inline check vs. sweeper vs. delayed jobs; and in both cases, *where the fact of
record is written*.
**Preferred:** the transactional outbox + a worker (the direct payoff of "booking as
immutable fact"), and a sweeper for hold expiry. The system now has two clocks:
request time and background time.
**Seeds:** there is machinery a request log cannot see. "The booking succeeded but
the webhook never arrived" is currently an unanswerable sentence — on purpose.

## S6 — Flying blind (resolved)

**Req:** "something's slow" and "the webhook never arrived," and no one can answer
either. **Break:** you literally cannot — the async boundary from S5 makes grepping
insufficient, which is exactly why observability lands *now* and not earlier.
**Branches:** what to instrument first — logs vs. metrics vs. tracing — under a fixed
effort budget. **Preferred:** RED metrics + one end-to-end trace that crosses the
async boundary (request → outbox → worker → partner), established now because this
is the first production system.
**Seeds:** this instrument panel reads every later number — and a breaking change is
coming.

## S7 — Change without downtime (temporal)

**Req:** a breaking schema change, zero downtime. **Predict:** what happens if you
just run the migration? **Break:** lock/incompatibility under load. **Branches:**
big-bang vs. expand-contract, lived as a migration narrative. **Preferred:**
expand-contract + canary + rehearsed rollback. **Retrospective:** the no-downtime
constraint retroactively justifies S1's model — the one-way-door lesson, felt.
**Seeds:** load is about to climb.

## S8 — Saturation (resolved)

**Req:** not uniform 10× — *one event goes on sale at 10:00 and everyone arrives in
the same minute.* This domain's signature traffic shape is a spike aimed at hot rows.
**Predict:** add instances — does it help?
**Break, twice:** (1) in-process state means instance #2 doesn't help — including the
S4 in-memory idempotency store, whose retry-safety silently regresses the moment a
retry lands on a different instance; (2) after state is externalized, instances
scale but *contention doesn't* — the hot rows are still hot, and the pool math bites:
N instances × pool size collides with `max_connections` (the visible fixed pool from
S0 was always going to become this trap).
**Branches:** stateful vs. stateless under identical load (config flag); then pooling
topology (per-instance pools vs. a shared pooler).
**Preferred:** externalize state + LB — and an honest accounting of what horizontal
scaling *cannot* fix. Name the doors not opened: waiting rooms, load shedding,
back-pressure.
**Seeds:** reads dominate the primary, and the hot-read pain is now unbearable.

## S9 — Read pressure (temporal)

**Req:** relieve the primary. **Break:** add a replica → user books, re-reads the
lagging replica, booking "missing." **Branches:** read-from-primary vs. replica
(config flag, measure the staleness window). **Preferred:** read-your-writes routing
on the critical path only. Applied replication + first taste of consistency models.
**Seeds:** hot reads are still expensive — and staleness has just been taught once.

## S10 — The cache burn (temporal)

**Req:** cut hot-read cost. **Break:** cache-aside wins… then serves a stale "free"
and you oversell. Staleness taught *twice on purpose* — replica lag and cache
staleness are the same disease on different substrates.
**Branches:** invalidation strategies + stampede risk, lived (win first, burn second).
**Preferred:** explicit invalidation on the booking path.
**Compounding coda:** fill the cache from the lagging replica and S9's bug walks back
in through a door S10 "correctly" closed — two individually sound decisions composing
into a failure. This is the most advanced taste lesson in the course; it costs one
demo.
**Seeds:** product goes B2B.

## S11 — Noisy neighbors (temporal, most pervasive)

**Req:** many operators, one platform. **Predict:** cheapest tenancy model — what's
the risk? **Break:** shared-schema; one tenant's load degrades all. **Branches:**
shared-schema → schema-per-tenant → DB-per-tenant, migrating one tenant out, costed
with real numbers on isolation / cost-per-tenant / blast radius. **Preferred:**
contested — the discriminating question is isolation-vs-cost tolerance. Note the
technique escalated with pervasiveness: the course structure now teaches one-way
doors explicitly.
**Seeds:** the biggest tenants go global.

## S12 — Going global (contested, close)

**Req:** multi-region, survive a regional outage. **Break:** writing in two places
breaks consistency — mostly ADR territory (too costly to build twice), but keep the
felt ethos with one small lab: inject ~150ms into the DB path (toxiproxy) and watch
booking p99 — the physics of distance, measured, not diagrammed.
**Branches:** name latency / residency / consistency-cost; connect straight back to
S9–S11's axes. **Preferred:** none handed over — "here's what you'd need to know,"
and the student writes the final ADR themselves.
**Closing ritual:** re-run the *untouched* S0 k6 baseline against the finished
architecture and read the delta out loud. The numbers are the certificate — that is
the "scalable backend" promise, kept and measured.

---

## Coverage map (what got added and why)

- **S5 (new)** closes the async gap: no scalable backend is synchronous-only, and it
  burns the holds fuel S0 explicitly planted.
- **S2** now exploits both built-in anomalies (seats vs. standing = two rungs of the
  isolation ladder) and adds constraints-as-concurrency-tools.
- **S1's break** moved off concurrency entirely (S2 owns it) onto expressiveness +
  read shape, with venue-as-first-class as the concrete requirement.
- **S8's traffic** is now the domain-realistic hot-event spike; pool math and the
  in-memory-idempotency regression give it a second, sharper break.
- **S10** gains the replica×cache compounding coda.
- **S12** gains a felt lab and the baseline-delta closing ritual.
- Named but deliberately not built: waiting rooms / load shedding (S8), payments,
  search. Absences are stated on camera; unexplained absence reads as oversight.
