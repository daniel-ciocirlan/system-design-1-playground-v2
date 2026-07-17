#!/usr/bin/env bash
# The S9 break, measured: book a seat, then IMMEDIATELY ask availability whether
# it is still free. With reads.route=replica and induced lag, the answer is the
# recent past: the seat you just paid for shows AVAILABLE.
#
#   CYCLES=20 ./labs/s9/stale_read.sh          # book -> read, count anomalies
#   PASS_TOKEN=0 CYCLES=20 ./labs/s9/stale_read.sh
#
# PASS_TOKEN=1 (default) sends the X-Consistency-Token from each booking
# response back on the follow-up availability read — the client half of
# read-your-writes. With reads.route=ryw the server routes token-carrying reads
# to wherever the answer is guaranteed current; a client that drops its token
# (PASS_TOKEN=0) is asking a question with no freshness requirement and may
# still see the past. Before the token exists (the break state), the knob is
# moot: there is no header to pass.
#
# Each cycle also measures the tokenless staleness window: how long the replica
# keeps serving AVAILABLE for a seat the primary already sold.
set -euo pipefail
cd "$(dirname "$0")/../.."

BASE="${BASE:-http://localhost:8080}"
CYCLES="${CYCLES:-20}"
PASS_TOKEN="${PASS_TOKEN:-1}"
# the tokenless catch-up poll costs one full lag window per cycle — turn it off
# (MEASURE_WINDOW=0) for big-CYCLES proof runs, where only the verdict matters
MEASURE_WINDOW="${MEASURE_WINDOW:-1}"

TOKEN=$(curl -s "$BASE/v1/auth/login" -H 'Content-Type: application/json' \
  -d '{"email":"ada@example.com","password":"demo"}' | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')
[ -n "$TOKEN" ] || { echo "login failed — is the stack up and seeded?"; exit 1; }

# grab CYCLES bookable seats up front (one query, not one per cycle)
mapfile -t SEATS < <(docker compose exec -T postgres psql -U ticketing -d ticketing -Atc "
  select s.event_id || ' ' || s.id
  from seats s join events e on e.id = s.event_id
  where s.status = 'AVAILABLE' and e.status = 'ON_SALE'
  order by s.id limit $CYCLES")
[ "${#SEATS[@]}" -eq "$CYCLES" ] || { echo "only ${#SEATS[@]} available seats found"; exit 1; }

seat_status() { # $1 event, $2 seat, $3 consistency token ('' = none)
  local hdr=()
  [ -n "$3" ] && hdr=(-H "X-Consistency-Token: $3")
  curl -s "${hdr[@]}" "$BASE/v1/events/$1/availability" | python3 -c "
import json, sys
d = json.load(sys.stdin)
print(next(s['status'] for sec in d['sections'] for r in sec.get('rows', [])
           for s in r['seats'] if s['id'] == $2), end='')"
}

anomalies=0
windows=()
echo "cycle | booked seat | immediate read | staleness window"
for ((i = 0; i < CYCLES; i++)); do
  read -r EVENT SEAT <<<"${SEATS[$i]}"
  RESP_HEADERS=$(mktemp)
  BODY=$(curl -s -D "$RESP_HEADERS" "$BASE/v1/events/$EVENT/bookings" \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d "{\"seatIds\":[$SEAT]}")
  if ! grep -q '"status":"CONFIRMED"' <<<"$BODY"; then
    echo "  $i   | booking of seat $SEAT failed: $BODY"; rm -f "$RESP_HEADERS"; continue
  fi
  CTOKEN=$(awk -F': ' 'tolower($1)=="x-consistency-token" {printf "%s",$2}' "$RESP_HEADERS" | tr -d '\r')
  rm -f "$RESP_HEADERS"
  [ "$PASS_TOKEN" = "1" ] || CTOKEN=""

  T0=$(date +%s.%N)
  STATUS=$(seat_status "$EVENT" "$SEAT" "$CTOKEN")
  VERDICT="fresh"
  if [ "$STATUS" = "AVAILABLE" ]; then VERDICT="STALE"; anomalies=$((anomalies + 1)); fi

  # tokenless polls until the replica catches up = the anonymous-browser window
  WINDOW="-"
  if [ "$MEASURE_WINDOW" = "1" ]; then
    WINDOW="0.0s"
    if [ "$(seat_status "$EVENT" "$SEAT" "")" = "AVAILABLE" ]; then
      while [ "$(seat_status "$EVENT" "$SEAT" "")" = "AVAILABLE" ]; do sleep 0.2; done
      WINDOW=$(python3 -c "import time; print(f'{time.time() - $T0:.1f}s')")
    fi
  fi
  if [ "$CYCLES" -le 50 ]; then
    printf '%5s | seat %-6s | %-9s %s | %s\n' "$i" "$SEAT" "$STATUS" "($VERDICT)" "$WINDOW"
  elif [ $(( (i + 1) % 100 )) -eq 0 ]; then
    echo "  ...$((i + 1))/$CYCLES cycles, $anomalies anomalies so far"
  fi
done

echo
echo "anomalies (just-bought seat read back AVAILABLE): $anomalies / $CYCLES"
