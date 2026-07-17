# labs/s9 — read pressure: the replica, the lag knob, the stale read

The S9 arena. A second postgres (`postgres-replica`) follows the primary over
streaming replication; these scripts make its one lie — *the recent past,
presented as the present* — visible, measurable, and then impossible for the
person it would actually hurt.

## The pieces

| File | What it does |
|---|---|
| `primary-init.sh` | first-boot init on the PRIMARY: replication role + pg_hba entry. Runs only on a fresh volume — adding S9 to an old stack needs `docker compose down -v` + re-seed |
| `lag.sh <delay\|off>` | the staleness knob: sets `recovery_min_apply_delay` on the replica (reloadable, no restart). WAL still *arrives* instantly; commits *apply* late |
| `stale_read.sh` | the break, measured: book a seat, immediately read availability, count how often the seat you just paid for shows AVAILABLE — plus the staleness window a tokenless reader sees |

## The demos

```bash
# 1. the break (set reads.route=replica in config/docker.properties, ./deploy.sh)
./labs/s9/lag.sh 5s
CYCLES=20 ./labs/s9/stale_read.sh          # recorded: 20/20 stale, window ~5.0s

# 2. the trap — same run, lag off
./labs/s9/lag.sh off
CYCLES=10 ./labs/s9/stale_read.sh          # recorded: 0/10 — idle same-host replication
                                           # usually wins the race. THAT is why it ships.

# 3. the fix (reads.route=ryw, ./deploy.sh)
./labs/s9/lag.sh 5s
MEASURE_WINDOW=0 CYCLES=1000 ./labs/s9/stale_read.sh    # recorded: 0/1000
PASS_TOKEN=0 CYCLES=5 ./labs/s9/stale_read.sh           # 5/5 stale — drop your token,
                                                        # lose your guarantee (by design)
./labs/s9/lag.sh off
```

## Useful windows

```bash
psql -h localhost -p 5433 -U ticketing ticketing   # the replica (read-only; try an INSERT)
docker compose exec postgres psql -U ticketing -c \
  "select application_name, state, replay_lag from pg_stat_replication" ticketing
curl -s localhost:8080/metrics | grep -E "db_reads_total|ryw_|replication_replay"
```

Grafana (profile `obs`, :3001) has the S9 row: routed reads by pool, replay lag,
and the RYW tax (token reads that paid a primary trip because the replica was
behind).
