# Scoreboard — what this system survives

One system, twelve upgrades. Every station first **breaks** the system, then fixes
it and adds the attack to [the gauntlet](labs/gauntlet/) — which must stay green
forever. This page is the running score: replicate every number on your own machine.

```bash
./labs/gauntlet/gauntlet.sh    # replay every attack this system has ever survived
```

## The road (and the boss fight)

Everything before S8 was armor-forging — and at S8 the boss came. One event, the
whole crowd in minute one. **The armor held:** 2,535 tickets sold exactly once in
every run, through session detonations, a double-charge relapse, a reconciler
race, a pool-budget lockout, and a payment-provider brownout. What remains is
physics — and it has begun: S9 delivered the first law (a copy of the data is
always a copy of the **past**), S10 compounded it (two copies, each handled
correctly, can lie longer together than either alone), and S11 priced the
social physics: shared infrastructure means one tenant's stampede is everyone's
p99, until you name the tenants and budget the substrate. S12 ended the road
with the last law — distance multiplies by chattiness (a checkout is a
measured **19 round trips**; at +300ms the pool, not the code, failed first)
— and then kept the promise made in this file's first version: the untouched
S0 profile ran against the final system, and **every number answered to the
baseline** — booking p95 ×1.05 for twelve stations of guarantees, zero
failures, every delta explained out loud. The road is walked.

```mermaid
flowchart LR
    S0["S0<br/>Baseline"] --> S1["S1<br/>Data shape"] --> S2["S2<br/>The last seat"] --> S3["S3<br/>Contracts"] --> S4["S4<br/>Retries & money"]
    S4 --> S5["S5<br/>Deferred work"] --> S6["S6<br/>Observability"] --> S7["S7<br/>Zero-downtime change"] --> S8{{"S8 — THE SPIKE<br/>everyone at 10:00"}}
    S8 --> S9["S9<br/>Read replicas"] --> S10["S10<br/>Caching"] --> S11["S11<br/>Multi-tenancy"] --> S12["S12<br/>Going global"]

    classDef done fill:#16a34a,stroke:#14532d,color:#f0fdf4
    classDef todo fill:#e2e8f0,stroke:#94a3b8,color:#334155
    classDef slain fill:#166534,stroke:#facc15,color:#fef9c3
    class S0,S1,S2,S3,S4,S5,S6,S7,S9,S10,S11,S12 done
    class S8 slain
```

## The score so far

| Station | The attack | Before | After |
|---|---|---|---|
| **S0** | — (baseline: measured, not broken) | — | 69.7 req/s, 0 failures; booking p95 = 100ms gateway + **16ms us**. The numbers S12 answers to |
| **S1** | one venue's seat map edited per-event | two events at one venue **contradicted each other** (drifted copies of the same room) | geometry is one venue-owned template; the aggregate-as-lock duel: **13,629 vs 234 tps (58×)** |
| **S2** | simultaneous crowd vs one seat / 3 standing tickets | **664 double-sold seats, $2,600 charged to phantom owners, 61% of "sales" phantoms** in 30s | **0 anomalies, 0 aborts, 0 added latency** — a unique index and one ordered lock, not SERIALIZABLE |
| **S3** | rename one response field; paginate while the catalog changes | breakage shipped **silently** (`undefined` in the UI, load test green); offset walk lost/duplicated events **3/3 runs** | breakage caught pre-deploy (**exit 1, exact JSON path**); cursor walk **exact-once** under churn; contract enforced by build-breaking tests |
| **S4** | a timed-out checkout, retried by a partner's client | partner saw **two timeouts** and believed nothing was booked; the DB held **2 CONFIRMED bookings + 2 charges, 497ms apart** — the customer paid **45,600 for a 22,800 intent** | same scenario: attempts 1–2 time out, attempt 3 collects **the original booking, byte-identical, exactly 1 charge**; a revoked partner is a 403, not a mystery |
| **S5** | slow the gateway under load; kill the webhook receiver; abandon holds | booking p95 = **the gateway's 2s, verbatim**; 151 PENDING bookings pinned **219 seats + 13 standing tickets forever**; an inline webhook pushed booking p95 to **2.99s and reads to 589ms** (pool starvation), and a dead receiver **rolled back settles with money taken** | booking p95 **123.7ms with the same slow sink**; abandoned holds swept within one interval; unheard charges **reconciled from the gateway's own ledger** (backfilled payment, replayable 201); 3-event backlog survived a hard restart, **zero lost** |
| **S6** | "something's slow" and "the webhook never arrived" | the app recorded **zero request durations** (the only stopwatch was the client's), and the webhook question took psql archaeology: a LIKE over payloads, no link to the request, no history, no proof the worker was alive | per-route p95 from our own histograms (verified against k6: **112.5 vs 111.8ms**); a partner meltdown drawn live (**436 queued, oldest 87s**) while booking p95 stayed **116ms flat**; the 3 AM question answered in **0.6s** by one correlation id crossing the async boundary — all for **~1.5ms** of overhead |
| **S7** | split a 1M-row column on a running system | the one-transaction migration held **ACCESS EXCLUSIVE for 10.9s** (pool queued 73 deep, starvation spread to unrelated routes), then the mixed-version window burned every login: **715 failed requests, login success 2%** | expand→migrate→contract under continuous load: five rolling deploys + a **1M-row online backfill in 78s** + a **rehearsed rollback** — **0 failed requests**, booking p99 peaked at 227ms (budget 250), pool waiting zero throughout. Bonus honesty: `forced_relogins: 27` — zero downtime and "everyone got logged out" are both true |
| **S8** | **THE SPIKE** — one drop (2,535 tickets), the whole crowd in minute one; plus round-robin vs every piece of in-process state | in-memory sessions × round-robin: **1 login, 20 requests → 10×200/10×401 exactly** (relogin churn 2.8/s while http_req_failed read 0.00%); memory idempotency × replicas: the S4 retry storm drew blood again — **one intent, two CONFIRMED bookings, two charges**; the gauntlet then caught **our own scale-out bug** (two reconcilers, one booking, two payments) | sessions in the DB (V11) → **forced_relogins: 0** through a rolling restart, any replica serves anyone (ip_hash retired); memory store **deleted**; reconciler row-locked + V12 money constraint → **15/15**. The boss, measured: 1@500 = 4.64% failed → 2@500 = **0.00%**; 4@800 < 2@800 (the plateau inverts — regimes, not vibes); a 2s PSP brownout mid-drop → 2,535 × 502 → **all reconciled, zero lost money**; and **2,535 tickets sold exactly once in every run**. The armor held |
| **S9** | book a seat, then immediately ask availability whether it is still free — with reads on a streaming replica and 5s of replication lag | **20/20** immediate reads said the just-paid-for seat was **AVAILABLE**, staleness window pinned at the lag (5.0s). The trap, measured: with lag off, **0/10** — an idle same-host replica usually wins the race, which is exactly why this ships and then burns | read-your-writes via a WAL-position token: **0/1,000** stale reads under the same 5s lag (a client that drops its token: 5/5 stale, **by design** — no claim, no guarantee). The win: **7,805/7,805 routed reads (100%)** left the primary during the 2m baseline, availability p95 16.9→**15.05ms**, booking p95 119.65 (token mint ≈ free); kill the replica and reads **fall back, zero failures**. Gauntlet **16/16** |
| **S10** | cache the hot reads — then sell tickets behind the cache, expire a hot key under a crowd, and compose the cache with the lagging replica | the win first: **18,123 → 38 db reads** (477×), hit ratio **99.80%**, availability p99 **28.8 → 5.2ms** at 300 rps. Then the burns: a booked seat offered to the public for **30.5s** (the full TTL), 7/7 phantom seats → 32 buyers = **32×409, 0 sales**; one key expiry under 64 readers = **64 database loads**; and the compounding coda — CORRECT invalidation + CORRECT routing = the refill cached the lagging replica's past, sale invisible for **32.6s**, worse than either layer alone | invalidation rides every availability-changing write, post-commit (booking, holds, sweeper, reconciler): sale visible to a tokenless read in **28.8ms**, phantom inventory **0/7**; single-flight + TTL jitter: the herd collapses **64 → 2** loads (one per app replica); and floor-gated fills — each invalidation stores its write's WAL position, refills must read at-or-past it: coda **32.6s → 0.4s**. Booking p95 pays **+1.7ms** for all of it (119.65 → 121.31). The gauntlet re-tripped on S9's weapon (the cache made tokenless reads fresh — the proof moved below the cache) and closed **17/17** |
| **S11** | one tenant's sold-out on-sale (MEGACORP, 800 rps of arrivals) vs every other organizer's steady storefront | while inventory lasted, the 100ms charge PACED the crowd: bystander p99 18.6 → 100.8ms. The moment it sold out, the retries had nothing pacing them — **643 failing grabs/s**, and tenant B (who changed nothing) hit availability p99 **964.7ms (52×)**, booking p99 766.8ms. Surprises, measured: an 8,120-tps pgbench storm inside the tenant's own SCHEMA moved B **not at all** (the wall is the shared app tier, not the engine), and the textbook concurrency bulkhead shed just **4 requests** from the storm (fast failures bound residency, not rate) | attribution always-on (every request counted + logged per tenant); a per-tenant **rate budget** (token bucket, 250 rps, shed never queued): the same hammer shed **41,044 requests at 571/s** and B was restored to **42.5ms / 165.7ms**. And extraction as an operation: MEGACORP migrated to its own database live — closure audit caught 3 illegal cross-tenant refs, checksums matched (6,940 seats / 1,736 payments), first tenant-side booking id **10,011,537** (the +10M sequence offset at work), spike landed **91,800 commits on their plane vs 17,743 shared**, and the rollback trap rehearsed: one post-cutover booking vanished on rollback and returned on re-route. Gauntlet **18/18** |

| **S12** | put 300ms of ocean between the app and its primary — and change nothing else | a checkout turned out to be a measured **~19 round trips**: +50ms of distance = booking med **1.08s** (from 121.7ms, pure physics); +150ms = **4.84s** — the *min* (2.98s) sits on the 19-RTT floor and the rest is pool queueing (S8's math at distance); +300ms = **16.3s and 1.07% hard 500s** (`active=10, idle=0, waiting=42` — Hikari's acquire timeout starved by distance alone; even a readiness probe tripped). Availability at every rung: **~2ms** — the replica and cache never crossed | **no second region — a decision**: writes keep one home *per tenant* (S11's extraction re-aimed as placement: MEGACORP's plane can live in Tokyo), reads are already global (S9/S10 built the read edge without knowing it), multi-master rejected with both price lists on the table (Spanner's commit-wait; DynamoDB's last-writer-wins — an oversell with a delay), and the real lever named: shrink the 19-RTT conversation (the S8 async door deletes 18). Then the ledger closed: the **untouched S0 profile** vs the final system — booking p95 **116 → 121.47ms (×1.05)** buying every guarantee since S2, availability median **9.6 → 2.57ms**, login p99 *improved*, **0 failures**; every delta explained in s12.md, and all 13 station tags still pass their own test suites. Gauntlet **19/19** — after drawing blood one final time: weapon 3 (S3's strict consumer) caught S8's drop-builder pricing seats from a **borrowed catalog tier** the event detail never publishes — latent since S8, rolled at random on the last day, diagnosed with S11's closure-audit query, remediated S11-style. Three stations' lessons closed a fourth station's bug: the gauntlet, working exactly as promised |

## Say it in a design review

What each station leaves you able to argue — with the evidence to back it:

- **S0:** "Booking p95 is 116ms, but 100 of that is the gateway — our budget is the
  other 16, and I can prove which side a regression lands on."
- **S1:** "The aggregate is the lock boundary. Model the whole map as one document
  and every sale serializes behind it — we measured 58× on this exact schema."
- **S2:** "That invariant is count-shaped, so a unique constraint can't enforce it —
  it needs a serialized decision point. And no, SERIALIZABLE everywhere isn't the
  answer: same correctness, 2,047 aborts we didn't have to pay."
- **S3:** "We'll ship it as expand/migrate/contract — build the new road, move the
  consumers, close the old one. And the contract isn't a wiki page; it fails the
  build when it drifts."
- **S4:** "A timeout is not a failure — it's an unknown outcome. Any client that
  retries needs an idempotency key, and the key must be claimed *inside* the same
  transaction that executes the intent, or you've just moved the race."
- **S5:** "Never do someone else's work on my request thread — write the fact and
  the intent-to-tell in one transaction, and let a worker own delivery. And a
  PENDING anything is unresolved money: the system needs a second clock that
  expires the stale and reconciles the unknown."
- **S6:** "RED per route, depth-and-age per queue, last-ran age per loop — that
  covers every incident we've staged. And two rules that bite: label cardinality
  is a budget, and the scrape must never borrow the resource it measures. Context
  that has to survive a queue gets stored in the queue — that's all a trace is."
- **S7:** "With two replicas there is no atomic schema+code swap — there's always
  a window, so we design what's true inside it: expand beside the old, backfill
  online in batches, move readers, rehearse the rollback, and ship the contract
  last and alone. Schema changes are measured in lock time, not statement count —
  we held ACCESS EXCLUSIVE for 10.9 seconds once, on purpose, so we never do it
  by accident."
- **S8:** "Scaling out is a statelessness test: every piece of in-process state is
  a bet on there being one process, and every 'correct on one instance' claim has
  a detonation date. Measure the curve - below saturation replicas buy nothing,
  past the shared bottleneck they subtract - and re-run every old attack after
  every topology change: our own reconciler double-paid a booking the day there
  were two of it. Availability bent; correctness did not. That asymmetry is the
  design."
- **S9:** "A replica is always a copy of the past — the design question is who is
  allowed to notice. Anonymous browsing can read seconds-old truth; the buyer who
  just paid must not. So we route by proof, not hope: the write hands back its
  WAL position and a read runs on the replica only if replay has passed it.
  Freshness is per-request, priced (one primary trip when behind), and default-off
  — and the replica is capacity, never a dependency: losing it costs headroom,
  not availability."
- **S10:** "A cache is a copy that admits it (the TTL is the admission), so the
  design work is bounding the lie: writes invalidate their own keys post-commit,
  misses are single-flight or they stampede the database they exist to protect,
  and every fill must prove it read at-or-past the last invalidation — because
  layers of copies compose: our correct invalidation plus our correct replica
  routing re-cached the past and lied for a full TTL. Caching isn't a speedup
  you sprinkle on; it's a consistency contract you operate — and each clause of
  ours has a number: 477× fewer reads, 64→2 herd, 32.6s→0.4s staleness, +1.7ms
  on the write."
- **S11:** "Multi-tenancy is a physics problem before it's a database-layout
  problem: on shared infrastructure, one tenant's stampede is everyone's p99,
  and it travels through whatever is shared — which, measured on this system,
  was the app tier, not the engine. So: attribute first (you can't manage what
  you can't name), then budget the substrate per tenant — and match the
  instrument to the storm: concurrency caps bound residency, rate limits bound
  storms; we measured a bulkhead shedding 4 of 592/s before switching. Move a
  tenant to their own database when their *existence* is the problem —
  compliance, blast radius, baseline load — not their traffic, and price the
  move honestly: soft references, duplicated geometry, scatter-gather reads,
  N× background clocks, and a rollback that's only safe until the first
  write."
- **S12:** "That endpoint is ~19 round trips with the database, so +50ms of
  distance is +1 second of checkout — and past the pool budget it stops being
  a latency problem: we measured 1.07% hard failures from distance alone,
  with zero extra load. Before we buy a region: reads are already global,
  only contested data needs a home, and the cheapest ocean is the
  conversation we don't have — async checkout deletes 18 of the 19 trips.
  If you still want two writers, pick your price list: commit-wait on every
  write, or last-writer-wins on somebody's seat."
