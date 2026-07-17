# Lab S8 — the boss fight: everyone at 10:00

One event goes on sale and the whole crowd arrives in the same minute. This lab
directory is the arena.

```bash
./labs/s8/drop_event.sh                      # THE DROP: a fresh event, every seat available
K6_SCRIPT=onsale.js K6_DURATION=90s SPIKE_RPS=150 \
  docker compose --profile load run --rm k6  # the spike, against the current topology

# the full fleet (8 named replicas + an nginx that knows them all):
docker compose -f docker-compose.yml -f labs/s8/compose.scale.yml up -d
./labs/s8/curve.sh        # same spike vs 1 -> 2 -> 4 replicas, fresh drop per rung
./labs/s8/pool_math.sh    # 8 replicas x pool 16 vs max_connections=100, then the fix
```

What the spike is allowed to produce: 201s (won a seat), 409s (lost the race —
under a rush, *most* buyers lose; that is arithmetic, not failure), 402s. What it
must never produce: 5xx, oversell (`labs/s2/anomalies.sql` stays empty), or a
double charge. The S2 constraints and S4 keys are what hold that line at full
crowd pressure — the gauntlet's older weapons, load-tested for real.

Host honesty: the whole fleet, postgres, and k6 share one machine. The curve's
*shape* is the lesson (what spreads with replicas, what serializes behind the
database); the absolute ceiling is partly the lab host's. Both get said out loud.

Recorded numbers live in `stations/s8.md`.
