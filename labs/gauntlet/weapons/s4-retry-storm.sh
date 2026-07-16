#!/usr/bin/env bash
# S4 retry storm — sends the same booking intent twice under one
# Idempotency-Key, the way a nervous client (or a flaky network) does.
# Pins: one booking, one charge, and a byte-identical replay carrying
# `Idempotency-Replayed: true`.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S4] retry storm: the same booking intent, sent twice with one key..."

# FIX (portability): was `gauntlet-$(date +%s%N)`. BSD `date` has no %N and
# emits a literal "N" — still a unique-looking string, so the weapon kept
# passing on macOS while proving nothing. gkey_suffix() is seconds + pid.
GKEY="gauntlet-$(gkey_suffix)"

read -r SEC4 EV4 < <("${PSQL[@]}" -F' ' -c "
  select sec.id, sec.event_id from sections sec
  join events e on e.id = sec.event_id and e.status = 'ON_SALE'
  where sec.standing_capacity is not null
    and sec.standing_capacity - (select count(*) from standing_tickets st where st.section_id = sec.id) >= 1
  order by sec.id desc limit 1")
if [[ -z "${SEC4:-}" ]]; then
  verdict "S4 retry storm" 1 "no standing room left anywhere — reseed"
else
  BODY4="{\"standing\": [{\"sectionId\": $SEC4, \"quantity\": 1}]}"
  R1=$(curl -s -X POST "$BASE/v1/events/$EV4/bookings" -H "Authorization: Bearer $PARTNER_TOKEN" \
        -H "Idempotency-Key: $GKEY" -H 'Content-Type: application/json' -d "$BODY4")
  R2=$(curl -s -D /tmp/gauntlet-replay-headers -X POST "$BASE/v1/events/$EV4/bookings" \
        -H "Authorization: Bearer $PARTNER_TOKEN" \
        -H "Idempotency-Key: $GKEY" -H 'Content-Type: application/json' -d "$BODY4")
  BID=$(jq -r '.bookingId // empty' <<<"$R1")
  CHARGES=$("${PSQL[@]}" -c "select count(*) from payments where booking_id = ${BID:-0} and status = 'SUCCEEDED'")
  if [[ -n "$BID" && "$R1" == "$R2" ]] \
     && grep -qi '^idempotency-replayed: true' /tmp/gauntlet-replay-headers \
     && [[ "$CHARGES" == 1 ]]; then
    verdict "S4 retry storm" 0 "booking #$BID once, replay byte-identical, exactly 1 charge"
  else
    verdict "S4 retry storm" 1 "bookingId='$BID', bodies match=$([[ "$R1" == "$R2" ]] && echo yes || echo NO), charges=$CHARGES"
  fi
  rm -f /tmp/gauntlet-replay-headers
fi
exit ${_VERDICT_RC}
