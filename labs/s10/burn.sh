#!/usr/bin/env bash
# The S10 burn, measured: without invalidation, the cached seat map lies for up
# to TTL after a sale. Two acts:
#
#   act 1 — the stale window: book a seat, poll the (tokenless) availability the
#           storefront shows everyone else; time how long the map keeps offering
#           the seat you already own.
#   act 2 — the conflict storm: sell several seats, then let 32 buyers shop from
#           the STALE map — every grab lands on a sold seat. Count the 409s, and
#           verify the S2 constraints held the line (zero oversells): staleness
#           after S2 costs conversion and trust, not correctness.
#
#   ./labs/s10/burn.sh            # SEATS=8 GRABS=32 by default
set -euo pipefail
cd "$(dirname "$0")/../.."

BASE="${BASE:-http://localhost:8080}"
SEATS="${SEATS:-8}"
GRABS="${GRABS:-32}"

TOKEN=$(curl -s "$BASE/v1/auth/login" -H 'Content-Type: application/json' \
  -d '{"email":"ada@example.com","password":"demo"}' | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')

# a hot event with enough free seats, straight from the primary
read -r EV <<<"$(docker compose exec -T postgres psql -U ticketing -d ticketing -Atc "
  select e.id from events e join seats s on s.event_id = e.id
  where e.status='ON_SALE' and s.status='AVAILABLE'
  group by e.id having count(*) > $((SEATS + 5)) order by e.id limit 1")"

seat_status() { # $1 seat id -> status per the PUBLIC (tokenless, cache-served) map
  curl -s "$BASE/v1/events/$EV/availability" | python3 -c "
import json,sys
d=json.load(sys.stdin)
print(next(s['status'] for sec in d['sections'] for r in sec.get('rows',[])
           for s in r['seats'] if s['id']==$1), end='')"
}

echo "== act 1: the stale window (event $EV) =="
# warm the cache with the pre-sale truth, then grab the first AVAILABLE seats
mapfile -t FREE < <(curl -s "$BASE/v1/events/$EV/availability" | python3 -c "
import json, sys
d = json.load(sys.stdin)
ids = [s['id'] for sec in d['sections'] for r in sec.get('rows', [])
       for s in r['seats'] if s['status'] == 'AVAILABLE']
print('\n'.join(map(str, ids[:$SEATS])))")
[ "${#FREE[@]}" -eq "$SEATS" ] || { echo "not enough free seats on event $EV"; exit 1; }

FIRST="${FREE[0]}"
T0=$(date +%s.%N)
curl -s -o /dev/null "$BASE/v1/events/$EV/bookings" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d "{\"seatIds\":[$FIRST]}"
echo "booked seat $FIRST; polling the public map..."
while [ "$(seat_status "$FIRST")" = "AVAILABLE" ]; do sleep 0.1; done
python3 -c "import time; print(f'the map admitted the sale after {time.time() - $T0:.1f}s (TTL-bound staleness)')"

echo
echo "== act 2: the conflict storm =="
# warm the cache with current truth, THEN sell more seats behind it
curl -s -o /dev/null "$BASE/v1/events/$EV/availability"
SOLD=()
for s in "${FREE[@]:1}"; do
  curl -s -o /dev/null "$BASE/v1/events/$EV/bookings" -H "Authorization: Bearer $TOKEN" \
    -H 'Content-Type: application/json' -d "{\"seatIds\":[$s]}"
  SOLD+=("$s")
done

# buyers behave honestly: they shop from whatever the PUBLIC map says right now
mapfile -t OFFERED < <(curl -s "$BASE/v1/events/$EV/availability" | python3 -c "
import json, sys
d = json.load(sys.stdin)
ids = [s['id'] for sec in d['sections'] for r in sec.get('rows', [])
       for s in r['seats'] if s['status'] == 'AVAILABLE']
print('\n'.join(map(str, ids[:${#SOLD[@]}])))")
PHANTOM=0
for s in "${SOLD[@]}"; do
  for o in "${OFFERED[@]}"; do [ "$s" = "$o" ] && PHANTOM=$((PHANTOM + 1)); done
done
echo "sold ${#SOLD[@]} seats after warming; the public map still offers $PHANTOM of them (phantom inventory)"

STATUSES=$(for i in $(seq 1 "$GRABS"); do echo "${OFFERED[$((RANDOM % ${#OFFERED[@]}))]}"; done | xargs -P 16 -I{} bash -c \
  "curl -s -o /dev/null -w '%{http_code}\n' -X POST '$BASE/v1/events/$EV/bookings' \
     -H 'Authorization: Bearer $TOKEN' -H 'Content-Type: application/json' -d '{\"seatIds\":[{}]}'")
C201=$(grep -c '^201$' <<<"$STATUSES" || true)
C409=$(grep -c '^409$' <<<"$STATUSES" || true)
ANOM=$(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA -f - < labs/s2/anomalies.sql | grep -c . || true)
echo "$GRABS buyers shopping from the public map: ${C201}x201, ${C409}x409, anomalies=$ANOM"
echo "(phantom > 0 = conflicts are the CACHE lying; phantom = 0 = conflicts are real contention)"
