#!/usr/bin/env bash
# S10 poisoned refill — 2s of replication lag plus a warmed cache: book a seat,
# then read the PUBLIC availability map with no token at all.
# Pins: invalidation plus the floor-gated fill beat both the cache and the lag
# (the sale is visible instantly), and the cache is provably in play — a hit
# follows the fill.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S10] poisoned refill: lag + warmed cache; the public map must admit a sale instantly..."
./labs/s9/lag.sh 2s >/dev/null
read -r EV10 SEAT10 <<<"$("${PSQL[@]}" -c "select s.event_id||' '||s.id
  from seats s join events e on e.id = s.event_id
  where s.status='AVAILABLE' and e.status='ON_SALE' order by s.id limit 1")"
curl -s -o /dev/null "$BASE/v1/events/$EV10/availability"   # warm the pre-sale map
S10CODE=$(book "$EV10" "{\"seatIds\":[$SEAT10]}")
# TOKENLESS public read, immediately: invalidation emptied the key and the
# floor-gated fill must refuse the lagging replica — SOLD or the coda is back
S10READ=$(curl -s "$BASE/v1/events/$EV10/availability" \
  | jq -r --argjson s "$SEAT10" '[.sections[].rows[]?.seats[]|select(.id==$s).status][0]')
# and the cache must actually be in play: the read above filled it, so this hits
S10HITS0=$(docker compose exec -T app-blue curl -s localhost:8080/metrics \
  | awk '/^cache_requests_total\{result="hit"\}/ {print $2}'); S10HITS0=${S10HITS0:-0}
for i in 1 2 3 4; do curl -s -o /dev/null "$BASE/v1/events/$EV10/availability"; done
S10HITS1=$(docker compose exec -T app-blue curl -s localhost:8080/metrics \
  | awk '/^cache_requests_total\{result="hit"\}/ {print $2}'); S10HITS1=${S10HITS1:-0}
./labs/s9/lag.sh off >/dev/null
if [[ "$S10CODE" == 201 && "$S10READ" == "SOLD" && "$S10HITS1" -gt "$S10HITS0" ]]; then
  verdict "S10 poisoned refill" 0 "sale visible to the tokenless public map instantly under 2s lag; cache demonstrably serving (hits $S10HITS0->$S10HITS1)"
else
  verdict "S10 poisoned refill" 1 "book=$S10CODE read=$S10READ (expect SOLD) hits=$S10HITS0->$S10HITS1"
fi
exit ${_VERDICT_RC}
