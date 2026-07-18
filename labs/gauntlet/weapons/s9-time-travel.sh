#!/usr/bin/env bash
# S9 time travel — puts 2s of replication lag on the read replica, then runs
# book-then-instantly-read cycles carrying a consistency token.
# Pins: read-your-writes holds (0 stale reads) while the replica itself
# provably still holds the past — the control that proves the lag is real.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S9] time travel: 2s replication lag; book-then-instantly-read must never see the past..."
TOKEN=$(customer_token)

./labs/s9/lag.sh 2s >/dev/null
S9CYCLES=8; S9ANOM=0; S9CONTROL=""
# FIX (portability): was `mapfile -t` — bash 4+ only, and macOS ships bash 3.2.
S9SEATS=()
while IFS= read -r _row; do
  [[ -n "$_row" ]] && S9SEATS+=("$_row")
done < <("${PSQL[@]}" -c "select s.event_id||' '||s.id
  from seats s join events e on e.id = s.event_id
  where s.status='AVAILABLE' and e.status='ON_SALE' order by s.id limit $S9CYCLES")
# ${arr[@]+"${arr[@]}"}: bash 3.2 (macOS) calls an empty array unset under `set -u`
for row in ${S9SEATS[@]+"${S9SEATS[@]}"}; do
  EV9=${row%% *}; SEAT9=${row##* }
  H9=$(mktemp)
  curl -s -D "$H9" -o /dev/null -X POST "$BASE/v1/events/$EV9/bookings" \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d "{\"seatIds\":[$SEAT9]}"
  CT9=$(awk -F': ' 'tolower($1)=="x-consistency-token"{printf "%s",$2}' "$H9" | tr -d '\r'); rm -f "$H9"
  if [[ -z "$S9CONTROL" ]]; then
    # control, once: the REPLICA itself, inside the lag window, still holds the
    # past — proves the lag is real, i.e. the weapon is actually loaded.
    # (This control used to be a tokenless API read; S10's floor-gated cache
    # fills made those fresh too, and the gauntlet caught the change — so the
    # proof moved below the cache, to the database the lag actually lives in.)
    S9CONTROL=$(docker compose exec -T postgres-replica psql -U ticketing -d ticketing -Atc \
      "select status from seats where id = $SEAT9")
  fi
  ST9=$(curl -s -H "X-Consistency-Token: $CT9" "$BASE/v1/events/$EV9/availability" \
    | jq -r --argjson s "$SEAT9" '[.sections[].rows[]?.seats[]|select(.id==$s).status][0]')
  [[ "$ST9" == "SOLD" ]] || S9ANOM=$((S9ANOM+1))
done
./labs/s9/lag.sh off >/dev/null
if [[ "$S9ANOM" == 0 && "$S9CONTROL" == "AVAILABLE" ]]; then
  verdict "S9 time travel" 0 "$S9CYCLES token-carrying reads under 2s lag, 0 stale; the replica itself still held the past"
else
  verdict "S9 time travel" 1 "stale=$S9ANOM/$S9CYCLES replica_control=$S9CONTROL (expect AVAILABLE)"
fi
exit ${_VERDICT_RC}
