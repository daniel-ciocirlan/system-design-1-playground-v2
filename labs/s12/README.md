# labs/s12 — going global: the ocean, measured

The final station's physics lab. `wan.sh` puts a simulated ocean between the
app and its **primary** database — writes cross it, reads don't (the replica
and cache stay "local", which is exactly the multi-region read-replica shape).
The decision this evidence feeds lives in
[`docs/adr/0002-multi-region.md`](../../docs/adr/0002-multi-region.md) — but
write your own first: [`docs/adr/template.md`](../../docs/adr/template.md).

## The pieces

| File | What it does |
|---|---|
| `toxiproxy.json` | one proxy: `postgres-wan`, app-side 5432 → the real primary |
| `wan.sh` | the distance knob: `wan.sh 150` = 150ms RTT to the primary (config swap + restart to enter/leave; rung changes are instant); `wan.sh off` restores the direct path |

## The demo (recorded numbers in stations/s12.md)

```bash
./labs/s12/wan.sh 0          # proxy in the path, no distance — the control
# one booking: ~0.35s.  Then:
./labs/s12/wan.sh 150
# the same booking: ~3.2s. Availability: still ~0.13s (cache + replica).

# the rung table (S0-identical profile, 60s per rung):
for R in 0 50 150 300; do
  ./labs/s12/wan.sh $R
  K6_DURATION=60s docker compose --profile load run --rm k6
done
./labs/s12/wan.sh off
```

| RTT | booking med / p95 | login med | availability med | failed |
|---|---|---|---|---|
| 0ms | 121.7ms / 127.3ms | 32.6ms | 2.9ms | 0 |
| +50ms | 1.08s / 1.14s | 153.9ms | 2.4ms | 0 |
| +150ms | 4.84s / 8.86s | 353.7ms | 2.1ms | 0 (24 dropped) |
| +300ms | 16.3s / 26.1s | 953.6ms | 2.0ms | **1.07% — pool exhausted** |

Three findings, three regimes:

1. **The slope is chattiness.** (1080−122)/50 ≈ **19 round trips per
   booking** — a checkout is nineteen conversations with the database, and
   distance multiplies by nineteen. Login pays ~2.5; availability pays ~0.
2. **Past the pool's budget, physics compounds into queueing.** At +150ms the
   *minimum* booking is 2.98s (the pure 19-RTT floor) but the *median* is
   4.84s: connections are now held so long that 2 apps × 10 connections can't
   cover 5 bookings/s, and pool wait stacks on top of the ocean — S8's pool
   math, resurfacing at distance.
3. **At +300ms the system fails, not just slows.** Hikari's 5s acquire
   timeout fires (`active=10, idle=0, waiting=42` in the logs — even a
   readiness probe tripped) and 1.07% of requests become 500s, with zero
   extra load and zero broken code. Distance alone crossed the line from
   latency problem to availability problem.

## Useful windows

```bash
./labs/s12/wan.sh status                      # where does the write path go?
docker compose exec toxiproxy /toxiproxy-cli inspect postgres-wan
curl -s localhost:8080/metrics | awk '/hikari/'
```
