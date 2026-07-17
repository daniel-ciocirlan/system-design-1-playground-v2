#!/usr/bin/env bash
# S5 abandonment storm — takes a hold on a free seat, then walks away from it
# (expires it in place) and waits for one sweeper interval.
# Pins: an abandoned hold's inventory comes back — hold EXPIRED, seat AVAILABLE.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S5] abandonment storm: a hold taken, abandoned, and swept..."
# any on-sale event with a free seated seat — the arena wears out, don't hardcode
read -r EV5 SEAT5 <<<"$("${PSQL[@]}" -F' ' -c "select s.event_id, s.id from seats s
  join events e on e.id = s.event_id
  where s.status='AVAILABLE' and e.status='ON_SALE' order by s.id limit 1")"
HOLD5=$(curl -s -X POST "$BASE/v1/events/$EV5/holds" -H "Authorization: Bearer $PARTNER_TOKEN" \
  -H 'Content-Type: application/json' -d "{\"seatIds\":[$SEAT5]}" | jq -r '.holdId // empty')
if [[ -z "$HOLD5" ]]; then
  verdict "S5 abandonment storm" 1 "could not take a hold on event $EV5 seat $SEAT5"
else
  "${PSQL[@]}" -c "update holds set expires_at = now() - interval '1 second' where id = $HOLD5" >/dev/null
  sleep 7   # sweeper interval is 5s in compose config
  SEAT5_STATUS=$("${PSQL[@]}" -c "select status from seats where id = $SEAT5")
  HOLD5_STATUS=$("${PSQL[@]}" -c "select status from holds where id = $HOLD5")
  if [[ "$SEAT5_STATUS" == "AVAILABLE" && "$HOLD5_STATUS" == "EXPIRED" ]]; then
    verdict "S5 abandonment storm" 0 "hold $HOLD5 expired, seat $SEAT5 back on sale within one sweep"
  else
    verdict "S5 abandonment storm" 1 "seat=$SEAT5_STATUS hold=$HOLD5_STATUS — the leak is back"
  fi
fi
exit ${_VERDICT_RC}
