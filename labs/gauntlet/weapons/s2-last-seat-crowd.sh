#!/usr/bin/env bash
# S2 last-seat crowd — replays the double-sell race: 16 simultaneous buyers all
# reaching for the same single seat.
# Pins: exactly one owner (1x201, 15x409, exactly one booking_seats row).
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S2] last-seat crowd: 16 simultaneous buyers, one seat..."
TOKEN=$(customer_token)

SEAT=""; EVENT=""
for id in $(curl -s "$BASE/v1/events?limit=100" | jq -r '.items[] | select(.status=="ON_SALE").id'); do
  SEAT=$(curl -s "$BASE/v1/events/$id/availability" \
    | jq -r '[.sections[] | select(.kind=="SEATED") | .rows[].seats[] | select(.status=="AVAILABLE")][0].id // empty')
  if [[ -n "$SEAT" ]]; then EVENT=$id; break; fi
done
if [[ -z "$SEAT" ]]; then
  verdict "S2 last-seat crowd" 1 "no available seat found — reseed (docker compose down -v; up; seed)"
else
  STATUSES=$(seq 1 16 | xargs -P 16 -I{} bash -c \
    "curl -s -o /dev/null -w '%{http_code}\n' -X POST '$BASE/v1/events/$EVENT/bookings' \
       -H 'Authorization: Bearer $TOKEN' -H 'Content-Type: application/json' \
       -d '{\"seatIds\": [$SEAT]}'")
  WINS=$(grep -c '^201$' <<<"$STATUSES" || true)
  LOSSES=$(grep -c '^409$' <<<"$STATUSES" || true)
  OWNERS=$("${PSQL[@]}" -c "select count(*) from booking_seats where seat_id = $SEAT")
  if [[ "$WINS" == 1 && "$OWNERS" == 1 && "$LOSSES" == 15 ]]; then
    verdict "S2 last-seat crowd" 0 "seat $SEAT: 1x201, 15x409, exactly 1 owner in the database"
  else
    verdict "S2 last-seat crowd" 1 "seat $SEAT: ${WINS}x201, ${LOSSES}x409, $OWNERS owner row(s)"
  fi
fi
exit ${_VERDICT_RC}
