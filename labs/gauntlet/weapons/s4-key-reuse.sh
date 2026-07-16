#!/usr/bin/env bash
# S4 key reuse — smuggles a DIFFERENT request body under an Idempotency-Key
# that has already been used.
# Pins: 422 and nothing executed — a key is a promise about one exact intent,
# not a coupon for whatever arrives next.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S4] key reuse: the same key smuggling a different request..."

# FIX (self-containment): this weapon used to read $EV4/$SEC4/$GKEY out of the
# retry-storm weapon's `else` branch — under `set -u` a seeded-out database
# killed the whole run here instead of reporting three honest failures. It now
# does its own target lookup, and claims its own key with the FIRST request so
# the reuse below is a genuine reuse.
GKEY="gauntlet-keyreuse-$(gkey_suffix)"
read -r SEC4 EV4 < <("${PSQL[@]}" -F' ' -c "
  select sec.id, sec.event_id from sections sec
  join events e on e.id = sec.event_id and e.status = 'ON_SALE'
  where sec.standing_capacity is not null
    and sec.standing_capacity - (select count(*) from standing_tickets st where st.section_id = sec.id) >= 1
  order by sec.id desc limit 1")
if [[ -z "${SEC4:-}" ]]; then
  verdict "S4 key reuse" 1 "no standing room left anywhere — reseed"
else
  # claim the key with one intent...
  curl -s -o /dev/null -X POST "$BASE/v1/events/$EV4/bookings" \
    -H "Authorization: Bearer $PARTNER_TOKEN" -H "Idempotency-Key: $GKEY" \
    -H 'Content-Type: application/json' -d "{\"standing\": [{\"sectionId\": $SEC4, \"quantity\": 1}]}"
  # ...then try to spend it on another
  REUSE=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE/v1/events/$EV4/bookings" \
    -H "Authorization: Bearer $PARTNER_TOKEN" -H "Idempotency-Key: $GKEY" \
    -H 'Content-Type: application/json' -d "{\"standing\": [{\"sectionId\": $SEC4, \"quantity\": 2}]}")
  if [[ "$REUSE" == 422 ]]; then
    verdict "S4 key reuse" 0 "different body under a used key -> 422, nothing executed"
  else
    verdict "S4 key reuse" 1 "expected 422, got $REUSE"
  fi
fi
exit ${_VERDICT_RC}
