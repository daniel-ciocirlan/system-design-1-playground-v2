#!/usr/bin/env bash
# Turn the payment gateway's latency knob at runtime (the sim's test-mode dashboard).
#
#   ./labs/s4/slow_gateway.sh 1500    # charges now take 1.5s
#   ./labs/s4/slow_gateway.sh         # back to the pinned 100ms
set -euo pipefail
LATENCY=${1:-100}
curl -s -X POST "${GATEWAY_URL:-http://localhost:9090}/admin/knobs" \
  -H 'Content-Type: application/json' \
  -d "{\"latencyMs\": $LATENCY}"
echo
