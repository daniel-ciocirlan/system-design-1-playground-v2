# The gauntlet — every past break, replayed forever

Each station of this course fixes something by first breaking it. The break scripts
don't retire when the fix lands — they join this gauntlet, and **every later station
re-runs all of them**. Two reasons:

1. **Pride with evidence.** After each station you watch your system shrug off, in
   sequence, every attack that ever destroyed it. The list only grows.
2. **Regression drama.** Future stations change load-bearing walls (schema changes at
   S7, replicas at S9, caches at S10). If a new layer quietly re-breaks an old
   guarantee — say, a cache serving a stale "available" — the gauntlet catches it,
   in public, with the original weapon.

```bash
docker compose up -d && ./gradlew seed     # if not already running
./labs/gauntlet/gauntlet.sh
```

Exit 0 and `GAUNTLET SURVIVED: N/N` or exit 1 naming the weapon that drew blood.

## Layout

```
labs/gauntlet/
  gauntlet.sh          the runner: preflight, one login, run every weapon, tally
  common.sh            sourced by every weapon — $BASE, $PSQL, verdict(), book(), login
  weapons/
    s2-last-seat-crowd.sh
    s2-standing-stampede.sh
    ...                one file per weapon, 19 of them
```

**One weapon per file, and each one runs on its own:**

```bash
./labs/gauntlet/weapons/s4-retry-storm.sh
```

A standalone weapon does its own preflight and its own login, computes its own
targets, and prints one machine-readable line on stdout:

```
VERDICT PASS S4 retry storm :: booking #812 once, replay byte-identical, exactly 1 charge
```

Its exit status is 0 for PASS, 1 for FAIL. Everything else it prints — progress,
timing narration — goes to stderr, which is why the runner can capture the verdict
and still let the run narrate itself live.

The runner executes each weapon as a **separate process**. A weapon that dies
(syntax error, unbound variable, a stray `exit`) costs exactly one FAIL line —
`weapon crashed (exit N): …` — instead of taking the whole run down with it. A
regression arsenal that crashes tells you nothing.

### Knobs

| Env var | Effect |
|---|---|
| `STATION=4` | run only the weapons that exist by station 4 (`STATION=S4` works too) |
| `WEAPON=retry` | run only weapon files whose name contains this substring — a debugging aid |
| `BASE_URL` | where the app lives (default `http://localhost:8080`) |
| `GATEWAY_URL` / `SINK_URL` | payment gateway and webhook sink (defaults `:9090` / `:9091`) |

```bash
STATION=4 ./labs/gauntlet/gauntlet.sh    # THE GAUNTLET — 9 weapons (stations S0-S4)
WEAPON=s5 ./labs/gauntlet/gauntlet.sh    # just the three S5 weapons
```

Weapons run in **station order** — the files are sorted by the number in the `s<N>-`
prefix, numerically, so `s10` follows `s9` instead of jumping ahead of `s2`.

## The weapons

| Weapon | Origin | What it proves now |
|---|---|---|
| [last-seat crowd](weapons/s2-last-seat-crowd.sh) | S2 | 16 simultaneous buyers of one seat → exactly one owner (1×201, 15×409, one row) |
| [standing stampede](weapons/s2-standing-stampede.sh) | S2 | 16 buyers vs 3 remaining standing tickets → sold never exceeds capacity |
| [anomaly sweep](weapons/s2-anomaly-sweep.sh) | S2 | the detector queries that once found 664 double-sells return zero rows |
| [catalog churn](weapons/s3-catalog-churn.sh) | S3 | cursor pagination stays exact-once while the catalog is rewritten mid-walk |
| [offset ghost](weapons/s3-offset-ghost.sh) | S3 | the drift-prone `offset` parameter stays dead (400 with a pointer) |
| [strict consumer](weapons/s3-strict-consumer.sh) | S3 | partner-sim's shape checks — the whole `docs/api.md` contract — all pass |
| [retry storm](weapons/s4-retry-storm.sh) | S4 | the same intent sent twice under one Idempotency-Key → one booking, one charge, byte-identical replay |
| [key reuse](weapons/s4-key-reuse.sh) | S4 | the same key smuggling a different request → 422, nothing executed |
| [stranger at the gate](weapons/s4-stranger-at-the-gate.sh) | S4 | no token → 401 with a structured body; a revoked partner token → 403 |
| [abandonment storm](weapons/s5-abandonment-storm.sh) | S5 | an abandoned hold's inventory returns via the sweeper within one interval |
| [unheard charge](weapons/s5-unheard-charge.sh) | S5 | gateway outlives our timeout → the reconciler settles the PENDING booking from the gateway's own ledger |
| [silent partner](weapons/s5-silent-partner.sh) | S5 | webhook receiver dead → bookings unaffected; the outbox retries with backoff and drains on recovery |
| [vanished webhook](weapons/s6-vanished-webhook.sh) | S6 | one correlation id follows a booking across the async boundary — request → outbox row → worker log → the partner's own receipt; `/metrics` knows the queue depth |
| [live rewire](weapons/s7-live-rewire.sh) | S7 | both replicas rolling-restarted while requests never stop → zero failures; the contracted schema holds |
| [stampede](weapons/s8-stampede.sh) | S8 | one login honored by every replica (round-robin, no stickiness); 64 simultaneous grabs at a fresh drop → 201s and 409s only, zero 5xx, zero anomalies |
| [time travel](weapons/s9-time-travel.sh) | S9 | 2s of replication lag; the replica itself still holds the past (the lag is real) but token-carrying book-then-read cycles never do — read-your-writes holds |
| [poisoned refill](weapons/s10-poisoned-refill.sh) | S10 | 2s lag + a warmed cache: book, then read the PUBLIC map with no token — invalidation and the floor-gated fill beat both the cache and the lag; and the cache must provably be in play (a hit follows) |
| [noisy neighbor](weapons/s11-noisy-neighbor.sh) | S11 | one tenant blows past its request-rate budget → shed with 429s; another tenant's event answers instantly throughout; attribution names the hog |
| [ocean crossing](weapons/s12-ocean-crossing.sh) | S12 | 300ms RTT to the primary: a full checkout and its idempotent retry stay correct and byte-identical, exactly one owner lands; the public read path answers in milliseconds — reads never cross |

## Adding a weapon

Copy the closest existing file, rename it `s<station>-<kebab-slug>.sh`, keep the
four-line header (what it replays, what it pins), and add a row above. The runner
picks it up from the directory listing — there is no registry to update. Two house
rules:

- **`set -uo pipefail`, never `set -e`.** A weapon must always reach its `verdict`
  call; a failed probe is evidence, not a reason to abort.
- **No GNU-isms.** Students run macOS. No `date +%s%N` (use `gkey_suffix`), no
  `shuf` (use `shuffle_lines`), no `mapfile`, no `head -n -1`, no `grep -P`, no
  `readlink -f`, no `sed -i` without a suffix argument. These fail *silently* often
  enough to be dangerous: `date +%s%N` on BSD emits a literal `N`, which is still a
  unique-looking idempotency key, so the weapon keeps passing while proving nothing.

Notes: the run mutates the catalog (books one seat, sells out one small standing
section, briefly inserts DRIFT events and cleans them up). It is also coupled to the
seed data — the S4–S8 weapons use the seeded partner tokens
`tk_live_tickethub_c8f2a9d4e61b7305` (active) and `tk_live_retired_partner_00000000`
(revoked). Reset anytime with
`docker compose down -v && docker compose up -d && ./gradlew seed`.
