# S5 lab — the two clocks

Requests answer on request time. Some truths only become true LATER — holds expire,
unknown charges resolve, partners get told. This lab makes both clocks visible.

## The coupling break (recorded numbers)

The gateway's latency is your latency (registry #8, the motivation for async):

```bash
./labs/s4/slow_gateway.sh 2000
K6_DURATION=30s docker compose --profile load run --rm k6
# recorded: booking p95 = 2.0s EXACTLY (the gateway's number, worn as ours), and
# 151 requests failed at our 2s payment timeout — each one a PENDING booking
# holding seats: 219 seats + 13 standing tickets stuck in limbo, pre-sweeper
./labs/s4/slow_gateway.sh 100
```

An inline webhook doubles the coupling. Recorded on the TEMP inline build
(s5.md documents the code) with the sink at +2000ms:

| | inline webhook | outbox (same slow sink) |
|---|---|---|
| booking p95 | **2.99s** | **123.7ms** |
| availability p95 | **589ms** (pool starvation!) | 16.6ms |
| sink DEAD | **500 + rolled-back settle + leaked seat, money taken** | 201, backlog drains later |

The availability number is the sleeper lesson: bookings holding pool connections
through a 2s POST starved every READ in the system. Latency coupling is never
contained to the coupled endpoint.

## The abandonment storm

```bash
./labs/s5/abandonment.sh          # 5 holds taken, abandoned, swept within ~6s
```

## Watch the outbox think

```bash
# terminal 1: make the partner flaky
curl -s -X POST localhost:9091/admin/knobs -d '{"failRate":1}'   # dead
curl -s -X POST localhost:9091/admin/knobs -d '{"failRate":0}'   # recovered

# terminal 2: the ledger of undelivered truth
docker compose exec -T postgres psql -U ticketing -d ticketing \
  -c "select status, count(*), max(attempts) from outbox group by status"

# the partner's view (deliveries are deduped by X-Webhook-Delivery id):
curl -s localhost:9091/events | jq '{count, uniqueDeliveries}'
```

Restart-with-backlog (recorded: 3 events queued, hard `docker compose restart app`,
zero lost — 6/6 unique deliveries after recovery): the outbox rows ARE the queue,
and they were committed with their bookings.

## The reconciler closes the S4 cliffhanger

```bash
./labs/s4/slow_gateway.sh 3000    # gateway outlives our 2s timeout
# book with an Idempotency-Key -> 502, booking PENDING, 0 payment rows
./labs/s4/slow_gateway.sh 100
sleep 18                          # stale threshold (10s) + sweep interval (5s)
# recorded: booking CONFIRMED, payment row backfilled from the gateway's ledger,
# keyed retry replays 201 (Idempotency-Replayed: true), webhook delivered
```
