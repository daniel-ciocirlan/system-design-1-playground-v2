#!/usr/bin/env bash
# The compounding coda: cache × replica. Both layers doing their job CORRECTLY —
# every write invalidates, every routed read goes to the replica — compose into
# a bug worse than either alone: the invalidation empties the key, the very next
# reader refills it FROM THE LAGGING REPLICA, and the pre-sale map is now not
# just served but CACHED — pinned for a full TTL, long after replication has
# caught up. S9's staleness was bounded by lag; this is bounded by TTL.
#
#   ./labs/s10/lag... run with replication lag on (see below); measures how long
#   the public map denies a sale. Fixed (S10-D): invalidation stores a freshness
#   floor (the write's WAL position) and fills read at-or-past it.
#
#   ./labs/s9/lag.sh 5s && ./labs/s10/coda.sh && ./labs/s9/lag.sh off
set -euo pipefail
cd "$(dirname "$0")/../.."

BASE="${BASE:-http://localhost:8080}"

TOKEN=$(curl -s "$BASE/v1/auth/login" -H 'Content-Type: application/json' \
  -d '{"email":"ada@example.com","password":"demo"}' | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')
read -r EV SEAT <<<"$(docker compose exec -T postgres psql -U ticketing -d ticketing -Atc "
  select s.event_id||' '||s.id from seats s join events e on e.id=s.event_id
  where s.status='AVAILABLE' and e.status='ON_SALE' order by s.id limit 1")"

seat_status() {
  curl -s "$BASE/v1/events/$EV/availability" | python3 -c "
import json, sys
d = json.load(sys.stdin)
print(next(s['status'] for sec in d['sections'] for r in sec.get('rows', [])
           for s in r['seats'] if s['id'] == $SEAT), end='')"
}

echo "replica lag right now: $(docker compose exec -T postgres psql -U ticketing -d ticketing -Atc \
  "select coalesce(max(replay_lag)::text,'(none)') from pg_stat_replication")"
curl -s -o /dev/null "$BASE/v1/events/$EV/availability"   # warm with pre-sale truth
T0=$(date +%s.%N)
curl -s -o /dev/null "$BASE/v1/events/$EV/bookings" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d "{\"seatIds\":[$SEAT]}"
echo "booked seat $SEAT on event $EV; the write invalidated its key (correctly)."

FIRST=$(seat_status)
echo "the very next public read refilled the cache and says: $FIRST"
while [ "$(seat_status)" = "AVAILABLE" ]; do sleep 0.5; done
python3 -c "import time; print(f'the public map finally admitted the sale after {time.time() - $T0:.1f}s')"
