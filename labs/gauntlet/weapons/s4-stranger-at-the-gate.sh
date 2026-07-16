#!/usr/bin/env bash
# S4 stranger at the gate — knocks on the booking endpoint with no credentials
# at all, then with a partner token that has been revoked.
# Pins: no token -> 401 with a structured UNAUTHORIZED body; revoked partner
# token -> 403.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S4] stranger at the gate: no credentials, then revoked credentials..."

# FIX (self-containment): $EV4/$BODY4 used to come from the retry-storm weapon's
# `else` branch. Own lookup, own guard.
read -r SEC4 EV4 < <("${PSQL[@]}" -F' ' -c "
  select sec.id, sec.event_id from sections sec
  join events e on e.id = sec.event_id and e.status = 'ON_SALE'
  where sec.standing_capacity is not null
    and sec.standing_capacity - (select count(*) from standing_tickets st where st.section_id = sec.id) >= 1
  order by sec.id desc limit 1")
if [[ -z "${SEC4:-}" ]]; then
  verdict "S4 stranger at the gate" 1 "no standing room left anywhere — reseed"
else
  BODY4="{\"standing\": [{\"sectionId\": $SEC4, \"quantity\": 1}]}"
  NOAUTH=$(curl -s -X POST "$BASE/v1/events/$EV4/bookings" -H 'Content-Type: application/json' -d "$BODY4")
  REVOKED=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE/v1/events/$EV4/bookings" \
    -H "Authorization: Bearer $REVOKED_PARTNER_TOKEN" \
    -H 'Content-Type: application/json' -d "$BODY4")
  if [[ "$(jq -r '.code' <<<"$NOAUTH")" == "UNAUTHORIZED" && "$REVOKED" == 403 ]]; then
    verdict "S4 stranger at the gate" 0 "no token -> 401 UNAUTHORIZED; revoked partner -> 403"
  else
    verdict "S4 stranger at the gate" 1 "no-token code=$(jq -r '.code' <<<"$NOAUTH"), revoked status=$REVOKED"
  fi
fi
exit ${_VERDICT_RC}
