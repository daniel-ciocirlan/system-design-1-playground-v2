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
physics — and at S9 the first law arrived: a copy of the data is always a copy
of the **past**. Caching, tenancy, and geography are next, and every one of them
answers to the S0 baseline at the end.

```mermaid
flowchart LR
    S0["S0<br/>Baseline"] --> S1["S1<br/>Data shape"] --> S2["S2<br/>The last seat"] --> S3["S3<br/>Contracts"] --> S4["S4<br/>Retries & money"]
    S4 --> S5["S5<br/>Deferred work"] --> S6["S6<br/>Observability"] --> S7["S7<br/>Zero-downtime change"] --> S8{{"S8 — THE SPIKE<br/>everyone at 10:00"}}
    S8 --> S9["S9<br/>Read replicas"] --> S10["S10<br/>Caching"] --> S11["S11<br/>Multi-tenancy"] --> S12["S12<br/>Going global"]

    classDef done fill:#16a34a,stroke:#14532d,color:#f0fdf4
    classDef todo fill:#e2e8f0,stroke:#94a3b8,color:#334155
    classDef slain fill:#166534,stroke:#facc15,color:#fef9c3
    class S0,S1,S2,S3,S4,S5,S6,S7,S9 done
    class S10,S11,S12 todo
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
