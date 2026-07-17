#!/usr/bin/env bash
# S5 silent partner — kills the partner's webhook receiver, books anyway, then
# brings the receiver back.
# Pins: bookings are unaffected by a dead downstream; the outbox queues, retries
# with backoff, and drains completely on recovery.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S5] silent partner: webhook receiver dies; bookings must not care..."
curl -s -X POST "$SINK/admin/knobs" -H 'Content-Type: application/json' -d '{"failRate": 1}' >/dev/null
SEAT5B=$(curl -s "$BASE/v1/events/5/availability" \
  | jq -r '[.sections[]|select(.kind=="SEATED").rows[].seats[]|select(.status=="AVAILABLE")][0].id')
BOOK5=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE/v1/events/5/bookings" \
  -H "Authorization: Bearer $PARTNER_TOKEN" -H 'Content-Type: application/json' \
  -d "{\"seatIds\":[$SEAT5B]}")
sleep 2
STUCK=$("${PSQL[@]}" -c "select count(*) from outbox where status='PENDING'")
curl -s -X POST "$SINK/admin/knobs" -H 'Content-Type: application/json' -d '{"failRate": 0, "latencyMs": 0}' >/dev/null
sleep 9   # backoff: 2s then 4s — the retry lands in this window
UNDELIVERED=$("${PSQL[@]}" -c "select count(*) from outbox where status='PENDING'")
if [[ "$BOOK5" == 201 && "$STUCK" -ge 1 && "$UNDELIVERED" == 0 ]]; then
  verdict "S5 silent partner" 0 "booking 201 with the sink dead; $STUCK queued, all drained on recovery"
else
  verdict "S5 silent partner" 1 "booking=$BOOK5, queued=$STUCK, still undelivered=$UNDELIVERED"
fi
exit ${_VERDICT_RC}
