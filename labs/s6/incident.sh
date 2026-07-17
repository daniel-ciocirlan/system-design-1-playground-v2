#!/usr/bin/env bash
# The scripted incident: the partner's webhook receiver degrades (slow AND flaky)
# while normal booking traffic flows. Before S6 this was invisible until a partner
# phoned. Now: watch http://localhost:3001 — booking latency stays FLAT (the S5
# outbox armor, finally visible as a picture) while outbox depth and oldest-age
# climb, and the deliveries panel turns from 'delivered' to 'retried'.
#
#   ./labs/s6/incident.sh          # degrade, generate traffic, then heal
set -euo pipefail
cd "$(dirname "$0")/../.."

BASE=${BASE_URL:-http://localhost:8080}
SINK=${SINK_URL:-http://localhost:9091}

echo "== partner-sink degrades: 4s latency, 80% failures (the partner doesn't know yet)"
curl -s -X POST "$SINK/admin/knobs" -d '{"latencyMs": 4000, "failRate": 0.8}'; echo

echo "== 90s of normal booking traffic (watch the dashboard while this runs)"
K6_DURATION=90s docker compose --profile load run --rm k6 2>/dev/null | grep -E 'create_booking|availability|http_req_failed' || true

echo
echo "== the numbers the dashboard was drawing:"
curl -s "$BASE/metrics" | grep -E '^outbox_(pending|dead|oldest)' || true

echo
echo "== the partner fixes their deploy:"
curl -s -X POST "$SINK/admin/knobs" -d '{"latencyMs": 0, "failRate": 0}'; echo
echo "watch outbox_pending drain to zero on the dashboard — no booking ever noticed."
