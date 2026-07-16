# S4 lab — the retry that charges twice

A client timeout is not a failure signal — it's an *unknown outcome* signal. The
server keeps working after the client hangs up. A client that treats "timed out" as
"didn't happen" and retries will execute the intent twice; when the intent moves
money, that's a double charge.

```mermaid
sequenceDiagram
    participant P as Partner client (500ms timeout)
    participant A as App
    participant G as Gateway (1500ms)
    P->>A: POST bookings (attempt 1)
    Note over P: 500ms... ABORT — "must have failed"
    P->>A: POST bookings (attempt 2, same intent)
    A->>G: charge #1 (still running!)
    A->>G: charge #2
    G-->>A: SUCCEEDED
    G-->>A: SUCCEEDED
    Note over P: partner saw 2 timeouts — believes NOTHING was booked
    Note over A: 2 CONFIRMED bookings, 2 charges — customer paid twice
```

## The break (works on any build — the client just doesn't send keys)

```bash
./labs/s4/slow_gateway.sh 1500      # the gateway has a bad day

PARTNER_TOKEN=tk_live_tickethub_c8f2a9d4e61b7305 STANDING=1 \
CLIENT_TIMEOUT_MS=500 RETRIES=1 IDEMPOTENCY=0 \
node labs/partner-sim/partner-sim.mjs
# -> attempt 1: TIMED OUT ... attempt 2: TIMED OUT ... (partner believes: nothing happened)

sleep 4
docker compose exec -T postgres psql -U ticketing -d ticketing -f - < labs/s4/double_charge.sql
# recorded on this machine: bookings 4558+4559, both CONFIRMED, both SUCCEEDED,
# 497ms apart — the customer paid 45,600 for a 22,800 intent and holds 4 tickets
```

## The fix, felt (same scenario, keys on)

```bash
PARTNER_TOKEN=tk_live_tickethub_c8f2a9d4e61b7305 STANDING=1 \
CLIENT_TIMEOUT_MS=600 RETRIES=3 \
node labs/partner-sim/partner-sim.mjs
# recorded: attempts 1-2 time out, attempt 3 -> 201 for the ORIGINAL booking,
# replay audit: byte-identical response, one booking, one charge
```

## The storm, not the pair — N simultaneous requests, one key

A sequential retry proves replay. It does NOT prove the thing that makes the key
claim load-bearing: that *concurrent* duplicates converge on one execution. A
door-side check ("have I seen this key?") passes the sequential test and fails
this one — both callers look, both see nothing, both execute.

```bash
./labs/s4/slow_gateway.sh 1500      # widen the in-flight window
./labs/s4/retry_storm.sh 8          # 8 simultaneous requests, ONE key
./labs/s4/slow_gateway.sh           # put the gateway back
```

Read the **elapsed** column: the winner takes about one gateway round trip, and
the losers take *the same time* — they are parked, waiting for an outcome that
isn't theirs, because the only honest answer to "did it work?" is the winner's.
Then read the verdict: one booking, one charge, one set of bytes, N callers.

(This is `IdempotencyIT.sixteenSimultaneousRequestsWithOneKeyExecuteExactlyOnce`
moved out of JUnit and into the open, where it can be watched.)

## The uglier sibling: the unheard charge (registry #4 — demo only, fix is a later station)

Make the gateway slower than OUR server-side timeout (`payment.timeout-ms` = 2000).
One command — it books, retries the same key, prints both ledgers, and restores
the knob on the way out:

```bash
./labs/s4/unheard_charge.sh
```

By hand, if you want to watch each step:

```bash
./labs/s4/slow_gateway.sh 3000
# book once with a key -> 502 PAYMENT_UNAVAILABLE, booking PENDING
# retry the same key    -> 409 IDEMPOTENCY_KEY_IN_FLIGHT (honest uncertainty)
docker compose logs payment-sim | tail -2
# gateway log: charge ... reference=booking-4561 -> SUCCEEDED   <- money moved
# our DB:     booking 4561 PENDING, zero payment rows           <- we don't know
./labs/s4/slow_gateway.sh 100
```

Idempotency keys turned "charged twice" into "honestly unresolved". Resolving the
unresolved — reconciliation — is deferred work, and deferred work is the next
station's whole subject.

Reset the knob (`./labs/s4/slow_gateway.sh`) before running anything else.
