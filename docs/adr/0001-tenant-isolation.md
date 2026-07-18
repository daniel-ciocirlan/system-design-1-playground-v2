# ADR 0001 — Tenant isolation: shared schema + admission control, extraction on demand

**Status:** accepted (S11) · **Owners:** platform · **Evidence:** `stations/s11.md`, `labs/s11/`

## Context

Organizers are tenants: their events, inventory, and money share one Postgres,
one Redis, one replica, one app tier. During MEGACORP's sold-out on-sale, the
crowd's failing retries (643/s, nothing to pace them) degraded every OTHER
organizer's availability p99 **52×** (18.6ms → 964.7ms) and booking p99 6.5×.
The neighbor's noise reached everyone through the **shared app tier** — and,
surprisingly, *not* through the database engine: a 16-client, 8,120-tps
pgbench storm inside the tenant's schema did not move bystander latency at
all on this hardware.

## Decision

1. **Attribution always-on** (V13 + `TenantDirectory`): every event-scoped
   request is counted and logged against its tenant. You cannot manage, bill,
   or evict what you cannot name.
2. **Per-tenant admission control always-on** (`TenantThrottle`): a token
   bucket per tenant (`tenant.max-rps`, default 250, burst 2×), shed with
   `429 TENANT_OVER_CAPACITY`, never queued. This is the fix for the measured
   break: the same hammer now sheds at 571/s and bystander p99 returns to
   42.5ms / 165.7ms. *(A concurrency bulkhead was tried first and shed almost
   nothing — fast-failing requests hold slots for ~20ms; concurrency bounds
   residency, and this storm's damage was rate.)*
3. **Shared schema remains the default residence.** Schema-per-tenant and
   db-per-tenant are **operations available on demand** (`labs/s11/`), not the
   resting state; the routing table (`tenant.route.*`) is normally empty.

## The measured cost table

| | Shared schema (default) | Schema-per-tenant | DB-per-tenant (extraction) |
|---|---|---|---|
| Perf isolation | none by structure — provided by **admission control** (measured: p99 975→43ms) | **none** (same engine: 8,120-tps storm in their schema, bystanders unmoved *and* unprotected — the wall is elsewhere) | engine + connection budget isolated (spike: 91,800 commits on their plane vs 17,743 shared); app tier still shared — cells are the next rung |
| Blast radius | everything shared | locks/DDL contained (exclusive lock on their table: bystander query 0.2s); per-tenant `pg_dump -n` | full: their storage, their `max_connections`, their crash |
| Cost per tenant | ~zero | ~zero (same instance) | one database + pool budget + a second of everything the second clock does |
| Migration effort | — | minutes (copy + checksums, measured) | a runbook: quiesce gate, closure audit (found 3 illegal cross-tenant refs), FK softening, geometry duplication, sequence offsets, checksums, cutover, **rollback safe only until the first write** (rehearsed: a post-cutover booking vanished and returned) |
| Ops burden | one of everything | one engine, N schemas of drift | N× migrations, N× sweepers/outboxes/reconcilers (built: they loop), scatter-gather reads, soft references, id-probe tax |

## The discriminating question

**"Is this tenant's problem their *load*, or their *existence*?"**
Load problems (stampedes, retry storms, hot on-sales) are solved by admission
control at the shared front — cheaper, instant, reversible, and the only thing
that actually moved bystander p99 on this system. Existence problems —
compliance/residency, contractual blast-radius, a tenant so big their
*baseline* consumes the engine, per-tenant backup/restore SLAs — justify
extraction, and its price is the whole right-hand column above.

## Doors deliberately not opened

Weighted fair queuing (idle capacity flows to whoever needs it); a concurrency
bulkhead **alongside** the rate budget (against slow-request hogs — the other
storm shape); distributed rate budgets (the bucket is per app process; N
replicas = N budgets); cell architecture (their own app tier, the isolation
rung above db-per-tenant); tenant-scoped identifiers (kills the id-probe tax);
shared-plane decommission after extraction.
