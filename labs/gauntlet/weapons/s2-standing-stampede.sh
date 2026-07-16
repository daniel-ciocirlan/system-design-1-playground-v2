#!/usr/bin/env bash
# S2 standing stampede — shrinks a standing section to 3 remaining, then sends
# 16 simultaneous buyers who each want 2 tickets.
# Pins: sold never exceeds capacity — the counter race stays fixed.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S2] standing stampede: shrink a section to 3 remaining, 16 buyers want 2 each..."
TOKEN=$(customer_token)

read -r SECTION CAPACITY < <("${PSQL[@]}" -F' ' <<'SQL'
with target as (
    select sec.id, count(st.id) as sold
    from sections sec
    join events e on e.id = sec.event_id and e.status = 'ON_SALE'
    left join standing_tickets st on st.section_id = sec.id
    where sec.standing_capacity is not null
    group by sec.id
    order by sec.id
    limit 1)
update sections set standing_capacity = target.sold + 3
from target where sections.id = target.id
returning sections.id, sections.standing_capacity;
SQL
)
if [[ -z "${SECTION:-}" ]]; then
  verdict "S2 standing stampede" 1 "no ON_SALE standing section found"
else
  EVENT2=$("${PSQL[@]}" -c "select event_id from sections where id = $SECTION")
  seq 1 16 | xargs -P 16 -I{} bash -c \
    "curl -s -o /dev/null -X POST '$BASE/v1/events/$EVENT2/bookings' \
       -H 'Authorization: Bearer $TOKEN' -H 'Content-Type: application/json' \
       -d '{\"standing\": [{\"sectionId\": $SECTION, \"quantity\": 2}]}'"
  read -r SOLD CAP < <("${PSQL[@]}" -F' ' -c \
    "select count(st.id), max(sec.standing_capacity) from sections sec
     left join standing_tickets st on st.section_id = sec.id where sec.id = $SECTION")
  if [[ "$SOLD" -le "$CAP" ]]; then
    verdict "S2 standing stampede" 0 "section $SECTION: $SOLD sold of $CAP capacity — never oversold"
  else
    verdict "S2 standing stampede" 1 "section $SECTION OVERSOLD: $SOLD sold of $CAP capacity"
  fi
fi
exit ${_VERDICT_RC}
