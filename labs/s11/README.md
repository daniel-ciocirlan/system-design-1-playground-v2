# labs/s11 — noisy neighbors: the interference, the three isolations, the budget

The S11 arena. One tenant's on-sale versus everyone else's p99 — and the three
ways out, each priced with a real measurement. The decision record lives at
[`docs/adr/0001-tenant-isolation.md`](../../docs/adr/0001-tenant-isolation.md).

## The pieces

| File | What it does |
|---|---|
| `make_tenant.sh` | mints MEGACORP: the organizer, a fresh sold-from-zero hot event on the biggest venue (its OWN pricing tier — a borrowed tier is a cross-tenant reference the extraction audit rejects), and points the demo partner token at it |
| `schema_per_tenant.sh` | branch (b): copy + checksums into a schema; the lock/backup blast-radius win; and the honest non-fix — a 16-client 8,120-tps pgbench storm in THEIR schema didn't move tenant B at all (the wall isn't the engine) |
| `migrate_tenant.sh` | branch (c): the extraction runbook — quiesce gate, closure audit + remediation, schema + flyway ledger, FK softening, scoped copy, sequence offset +10M, checksums, one-line cutover. `--rollback` un-routes (safe ONLY until the first tenant-side write — rehearse the trap) |

## The demos (recorded numbers in stations/s11.md)

```bash
./labs/s11/make_tenant.sh                                  # prints org + event id

# the interference (before): B's p99 alone vs during A's spike
SPIKE_RPS=0   A_EVENT=<id> K6_SCRIPT=neighbor.js docker compose --profile load run --rm k6
SPIKE_RPS=800 A_EVENT=<id> K6_SCRIPT=neighbor.js docker compose --profile load run --rm k6
#   selling phase:  B p99 18.6 -> 100.8ms (the charge paces the crowd)
#   sold-out phase: B p99 18.6 -> 964.7ms (52x — failing grabs have NO pacing)

./labs/s11/schema_per_tenant.sh                            # branch (b), measured

./labs/s11/migrate_tenant.sh                               # branch (c): extract
# placement: book on the event -> row in postgres-tenant-a only (id ~10,000,000+)
# traffic:   spike -> 91,800 commits tenant plane vs 17,743 shared
./labs/s11/migrate_tenant.sh --rollback                    # the one-way-door rehearsal

# the fix for the measured break (always-on): per-tenant rate budget
# rematch: 41,044 shed at 571/s; B restored to p99 42.5ms / 165.7ms
```

## Useful windows

```bash
psql -h localhost -p 5434 -U ticketing ticketing            # the tenant plane
curl -s localhost:8080/metrics | grep -E "tenant_http|tenant_shed"
docker compose logs app-blue | grep '"tenant":"org-7"'      # attributed log lines
```
