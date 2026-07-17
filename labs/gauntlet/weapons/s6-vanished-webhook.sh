#!/usr/bin/env bash
# S6 vanished webhook — stamps one correlation id on a booking and follows it
# across the async boundary: request -> outbox row -> worker log -> the
# partner's own receipt.
# Pins: one id tells the whole story, and /metrics knows the queue depth.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S6] vanished webhook: can one id tell the whole story, request to receipt?"
# FIX (portability): was `$(date +%s%N)` — GNU-only.
CID6="gauntlet-trace-$(gkey_suffix)"
SEAT6=$(curl -s "$BASE/v1/events/7/availability" \
  | jq -r '[.sections[]|select(.kind=="SEATED").rows[].seats[]|select(.status=="AVAILABLE")][0].id')
BOOK6=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE/v1/events/7/bookings" \
  -H "Authorization: Bearer $PARTNER_TOKEN" -H "X-Correlation-Id: $CID6" \
  -H 'Content-Type: application/json' -d "{\"seatIds\":[$SEAT6]}")
OUTROW=$("${PSQL[@]}" -c "select count(*) from outbox where correlation_id = '$CID6'")
RECEIPT=""
for i in $(seq 1 10); do   # worker polls every 500ms — the receipt lands fast
  RECEIPT=$(curl -s "$SINK/events" | jq -r --arg cid "$CID6" \
    '[.events[] | select(.correlationId == $cid)] | length')
  [[ "$RECEIPT" -ge 1 ]] && break
  sleep 1
done
WORKERLOG=$(docker compose logs app-blue app-green --since 2m --no-log-prefix 2>/dev/null \
  | grep -F "$CID6" | grep -c 'webhook delivery' || true)
# metrics are PER-REPLICA (a scrape through the LB sees one replica's counters,
# and a freshly-deployed twin may not have delivered anything yet) — ask both
# directly, the way Prometheus does, and accept a series present on EITHER
METRICS6=$( (docker compose exec -T app-blue curl -s localhost:8080/metrics 2>/dev/null;
             docker compose exec -T app-green curl -s localhost:8080/metrics 2>/dev/null) \
            | grep -oE '^(outbox_pending|webhook_deliveries_total)' | sort -u | wc -l)
if [[ "$BOOK6" == 201 && "$OUTROW" == 1 && "$RECEIPT" -ge 1 && "$WORKERLOG" -ge 1 && "$METRICS6" -ge 2 ]]; then
  verdict "S6 vanished webhook" 0 "one grep: request 201 -> outbox row -> worker log -> partner receipt, all '$CID6'"
else
  verdict "S6 vanished webhook" 1 "book=$BOOK6 outboxRow=$OUTROW receipt=$RECEIPT workerLog=$WORKERLOG metricSeries=$METRICS6"
fi
exit ${_VERDICT_RC}
