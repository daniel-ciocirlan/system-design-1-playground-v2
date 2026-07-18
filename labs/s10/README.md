# labs/s10 — the cache burn: the win, the lie, the herd, the compounding

The S10 arena. Redis serves the two hot reads; these scripts stage the three
ways a cache goes wrong — and the numbers that justify it anyway.

## The pieces

| File | What it does |
|---|---|
| `burn.sh` | act 1: book a seat, time how long the public map keeps offering it (the stale window). act 2: sell seats behind a warmed cache, count the *phantom inventory* the map still offers and the 409 storm it causes |
| `stampede.sh` | expire ONE hot key under 64 truly-simultaneous readers (`curl --parallel-immediate` — process-spawn stagger would hide the herd) and count the database loads it causes |
| `coda.sh` | the compounding: replication lag + CORRECT invalidation → the refill caches the replica's past, pinning staleness for a full TTL. Run with `../s9/lag.sh 5s` on |

## The recorded numbers (see stations/s10.md)

```bash
# the win (k6 hot-read profile, 300 rps on 3 events, 60s legs)
K6_SCRIPT=hotread.js docker compose --profile load run --rm k6
#   cache off: 18,123 db reads, availability p99 28.8ms
#   cache on:      38 db reads (477x), hit ratio 99.80%, p99 5.2ms

# the burn (commit B state — no invalidation): stale window 30.5s (the full
# TTL); phantom inventory 7/7; 32 buyers -> 0x201 / 32x409 / 0 oversells
./labs/s10/burn.sh

# the herd (commit B state — no single-flight): 64 readers, 64 loads
./labs/s10/stampede.sh          # after C: 2 (one per app replica)

# the compounding (commit C state — before floor-gated fills):
./labs/s9/lag.sh 5s && ./labs/s10/coda.sh && ./labs/s9/lag.sh off
#   before the floor: sale invisible for 32.6s (TTL-pinned — WORSE than S9's
#   raw 5s lag window). after: 0.4s, probe-bound.
```

## Useful windows

```bash
docker compose exec redis redis-cli --scan          # avail:{id} / event:{id} / floor:avail:{id}
docker compose exec redis redis-cli ttl avail:2     # the honesty countdown
docker compose exec redis redis-cli get floor:avail:2   # the key's freshness floor (a WAL position)
curl -s localhost:8080/metrics | grep cache_
```

Grafana (profile `obs`, :3001) has the S10 row: hit ratio, fills vs
invalidations vs single-flight waits, bypasses + errors.
