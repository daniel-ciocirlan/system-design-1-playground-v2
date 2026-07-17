# Lab S7 — change without downtime

One genuinely breaking schema change — `customers.full_name` split into
`first_name` + `last_name` — executed twice on the same 1M-row table:

1. **Naively**: one transaction (exactly what a default Flyway migration does),
   deployed as schema+code in one move. Recorded on this machine: the first
   `ALTER TABLE` took `ACCESS EXCLUSIVE` and held it through the full-table
   UPDATE — **10.9 seconds** in which every query touching `customers` queued
   (**73 threads deep** on a 10-connection pool; the starvation spilled onto
   routes that never touch customers). Then the mixed-version window: old code
   still running, `column "full_name" does not exist`, **login success rate 2%**,
   **715 failed requests (10.76%)** on a script that passes a rolling restart
   with zero. The naive SQL lives only in `stations/s7.md`'s appendix.
2. **Expand → migrate → contract** (the parallel change), with k6 running the
   whole time: V9 adds nullable columns (a no-op to every running reader);
   `backfill.sh` moves 1M rows online in batches (**78s, zero blocking**);
   readers deploy onto the new columns; a **rollback is rehearsed** mid-cycle
   (possible precisely because the old column is still dual-written); V10
   contracts. Five rolling deploys, **zero failed requests**, booking p99 never
   left its 250ms budget.

## Scripts

```bash
./labs/s7/inflate.sh [rows]          # add 1M synthetic customers — locking lessons need mass
./labs/s7/backfill.sh [batch] [nap]  # the online data migration: batched, idempotent, resumable
../../deploy.sh                      # build + rolling replace (blue then green), health-gated
../../deploy.sh --restart            # same-image rolling restart
```

Run everything with the deploy-watch profile in another terminal — it treats a
401 like a real customer would (re-login, retry) and counts them:

```bash
K6_SCRIPT=deploy.js K6_DURATION=15m docker compose --profile load run --rm k6
```

`forced_relogins` is the honest cost of every deploy: requests never fail, but
in-memory sessions die with each replica — operational success, product failure.
Externalizing session state is future work; until then, every deploy logs
everyone out, and this counter is how we know exactly how many.
