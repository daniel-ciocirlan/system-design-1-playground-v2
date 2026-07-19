# ADR 0002 — Going global: one write home per tenant, a read edge everywhere

**Status:** accepted (S12) · **Owners:** platform · **Evidence:** `stations/s12.md`, `labs/s12/`

> **Student note:** this is the *reference* ADR for the S12 exercise. Write
> yours first (`docs/adr/template.md`, bottom), then diff. A disagreement is a
> mistake in yours, a mistake in ours, or a difference in assumed requirements
> — deciding which is the skill.

## Context

MEGACORP's fans are in Tokyo; the primary is in Virginia. Physics sets the
floor: light in fiber covers ~200,000 km/s, so the ~10,900 km great-circle is
a ≥109ms round trip before a single switch is involved; real Virginia↔Tokyo
paths on public cloud inter-region matrices run ~150–170ms. No refactor
shrinks that number — but the system decides how many times it *pays* it.
Measured with `labs/s12/wan.sh` (the S0-identical baseline profile, only the
app→primary link carrying the added RTT):

| RTT to primary | booking med/p95 | login med | availability med | failed |
|---|---|---|---|---|
| 0ms (control) | 121.7 / 127.3ms | 32.6ms | 2.9ms | 0 |
| +50ms | 1.08s / 1.14s | 153.9ms | 2.4ms | 0 |
| +150ms | 4.84s / 8.86s | 353.7ms | 2.1ms | 0 (24 dropped) |
| +300ms | 16.3s / 26.1s | 953.6ms | 2.0ms | **1.07%** — pool exhausted |

Three findings. **The slope is chattiness**: (1080−122)/50 ≈ **19 round trips
per booking** — a checkout is nineteen conversations with the database, and
every kilometer multiplies by nineteen (login pays ~2.5; availability pays 0:
the replica and cache are already "local" — the read path went global back in
S9/S10 without knowing it). **Past the pool's budget, physics compounds into
queueing**: at +150ms the *minimum* booking is the pure 19-RTT floor (2.98s)
but the *median* is 4.84s — connections held 300× longer exhaust
2 apps × 10 connections, and pool wait stacks on the ocean (S8's math at
distance). **At +300ms the system fails**, not just slows: Hikari's 5s
acquire timeout fires (`active=10, waiting=42`) and 1.07% of requests become
500s — with zero extra load and zero broken code.

## Decision

1. **Inventory writes have exactly one home region — per tenant.** S11's
   extraction (`labs/s11/migrate_tenant.sh`) is a *placement* tool: MEGACORP's
   plane (their events, inventory, money) can land on a Tokyo primary, and
   their fans' 19 round trips become local again. Residency law
   ("Japanese data stays in Japan") is the same operation for a legal reason.
2. **Reads go everywhere.** Per-region streaming replicas + cache (S9/S10
   machinery unchanged); the RYW token already says "serve this read only if
   you've replayed my write" and is distance-agnostic by construction.
3. **Never multi-master on contested data.** Two writable regions selling the
   last seat is S2's race with no lock authority in scope. Systems that look
   multi-master either pay coordination latency on every write to restore a
   single order (Spanner's commit-wait — the ocean moved inside the database),
   or silently pick a winner after the fact (DynamoDB global tables'
   last-writer-wins — an overwritten seat sale is an oversell with a delay).
4. **Shrink the conversation before moving it.** 19 RTTs is a chattiness
   number, not a physics number. The async-checkout door priced at S8
   (202 + hold + outbox — most of it already built) turns the far-region
   checkout from 19 blocking round trips into one enqueue; batching claim
   statements attacks the same multiplier. Cheaper than any second region.

## The measured cost table

| | Single home + global read edge (kept) | Tenant-home placement (kept, on demand) | Active-active multi-master (rejected) |
|---|---|---|---|
| Last-seat correctness | S2 guarantees intact (one authority) | intact (one authority *per tenant*) | lost, or bought back with per-write coordination latency |
| Far-user write latency | full ocean × chattiness (measured above) | local for the tenant's own crowd; the ocean moves to cross-tenant ops | local — the one thing it genuinely buys |
| Residency | home region only | **the tool**: plane lands where law says | data everywhere — often the *problem*, not the answer |
| Ops burden | one write topology | S11's runbook per placed tenant (quiesce, closure audit, checksums, rollback trap) | conflict resolution as a permanent product surface |

## The discriminating question

**"Is this data contested across regions?"** A seat has one winner globally →
it needs one authority; placing that authority near its likely crowd is the
only real lever. A session, a cart, a browse cache have one owner or none →
replicate them freely to every edge. Route each table through that question
and the "global architecture" designs itself: contested data gets a home,
uncontested data gets copies.

## Doors deliberately not opened

Async checkout at the edge (priced at S8; the strongest alternative to any
geography work — named, not built); per-region cells (S11's door, one rung
up); CRDTs for genuinely uncontested aggregates (view counts, not seats);
Spanner-class external consistency (commit-wait: paying latency on every
write so ordering looks free); follower reads with bounded staleness as a
formal contract (S10's TTL was the informal version).
