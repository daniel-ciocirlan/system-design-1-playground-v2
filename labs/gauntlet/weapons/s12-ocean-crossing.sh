#!/usr/bin/env bash
# S12 ocean crossing — puts 300ms of RTT between the app and its primary, then
# runs a full checkout and its idempotent retry from across the ocean (~90s).
# Pins: slow is allowed, wrong is not — both calls correct and byte-identical,
# exactly one owner; and the public read path still answers in milliseconds,
# because reads never cross.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S12] ocean crossing: 300ms to the primary — slow is allowed, wrong is not (~90s)..."
TOKEN=$(customer_token)

./labs/s12/wan.sh 300 >/dev/null 2>&1
read -r EV12 SEAT12 <<<"$("${PSQL[@]}" -c "select s.event_id||' '||s.id
  from seats s join events e on e.id = s.event_id
  where s.status='AVAILABLE' and e.status='ON_SALE' order by s.id limit 1")"
KEY12="gauntlet-ocean-$(date +%s)-$RANDOM"
# a full checkout across the ocean, then the far-region retry with the same key
# (note the quiet assertion: $TOKEN survives both app restarts — sessions have
# lived in the database since S8)
B12A=$(curl -s -w '\n%{http_code}' -X POST "$BASE/v1/events/$EV12/bookings" \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: $KEY12" \
  -H 'Content-Type: application/json' -d "{\"seatIds\":[$SEAT12]}")
# FIX (portability): was `head -n -1` — a negative -n is GNU-only; BSD head
# rejects it. Bash's own suffix-strip removes the trailing status line.
B12ACODE=$(tail -1 <<<"$B12A"); B12ABODY=${B12A%$'\n'*}
B12B=$(curl -s -w '\n%{http_code}' -X POST "$BASE/v1/events/$EV12/bookings" \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: $KEY12" \
  -H 'Content-Type: application/json' -d "{\"seatIds\":[$SEAT12]}")
B12BCODE=$(tail -1 <<<"$B12B"); B12BBODY=${B12B%$'\n'*}
# the read path, DURING the ocean era: replica + cache are local by design
AV12=$(curl -s -o /dev/null -w '%{http_code} %{time_total}' "$BASE/v1/events/$EV12/availability")
AV12CODE=${AV12%% *}; AV12TIME=${AV12##* }
OWN12=$("${PSQL[@]}" -c "select count(*) from booking_seats where seat_id = $SEAT12")
./labs/s12/wan.sh off >/dev/null 2>&1
AV12OK=$(python3 -c "print(1 if float('$AV12TIME') < 0.5 else 0)")
B12SAME=$([[ "$B12ABODY" == "$B12BBODY" ]] && echo 1 || echo 0)
if [[ "$B12ACODE" == 201 && "$B12BCODE" == 201 && "$B12SAME" == 1 && "$OWN12" == 1 && "$AV12CODE" == 200 && "$AV12OK" == 1 ]]; then
  verdict "S12 ocean crossing" 0 "checkout + byte-identical replay at 300ms RTT, exactly 1 owner; the public map answered in ${AV12TIME}s — reads never crossed"
else
  verdict "S12 ocean crossing" 1 "codes=$B12ACODE/$B12BCODE identical=$B12SAME owners=$OWN12 avail=$AV12CODE/${AV12TIME}s"
fi
exit ${_VERDICT_RC}
