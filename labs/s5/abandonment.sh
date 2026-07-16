#!/usr/bin/env bash
# The abandonment storm: N holds are taken and everyone walks away. Without a
# sweeper the inventory is gone forever; with one, it returns within TTL + one
# sweep interval. (The demo backdates expires_at so you don't wait 5 minutes.)
#
#   ./labs/s5/abandonment.sh [event-id] [holds]
set -euo pipefail
cd "$(dirname "$0")/../.."

EVENT=${1:-2}
COUNT=${2:-5}
BASE=${BASE_URL:-http://localhost:8080}
TOKEN=${PARTNER_TOKEN:-tk_live_tickethub_c8f2a9d4e61b7305}
PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

echo "taking $COUNT holds on event $EVENT and walking away..."
for i in $(seq 1 "$COUNT"); do
  SEAT=$(curl -s "$BASE/v1/events/$EVENT/availability" \
    | jq -r '[.sections[]|select(.kind=="SEATED").rows[].seats[]|select(.status=="AVAILABLE")][0].id')
  curl -s -o /dev/null -X POST "$BASE/v1/events/$EVENT/holds" \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d "{\"seatIds\":[$SEAT]}"
done

HELD=$("${PSQL[@]}" -c "select count(*) from seats where event_id=$EVENT and status='HELD'")
echo "seats now HELD: $HELD — invisible to every other buyer"

echo "time passes (backdating the TTL)... the sweeper's next pass collects them:"
"${PSQL[@]}" -c "update holds set expires_at = now() - interval '1 second' where status='ACTIVE'" >/dev/null
sleep 6
echo "seats HELD after sweep: $("${PSQL[@]}" -c "select count(*) from seats where event_id=$EVENT and status='HELD'")"
"${PSQL[@]}" -F' ' -c "select status, count(*) from holds group by status order by status"
