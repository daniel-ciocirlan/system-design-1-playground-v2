#!/usr/bin/env bash
# The 3 AM drill, after S6: "we never got the webhook for our booking."
# One id, two greps, whole story — request, settle, outbox row, every delivery
# attempt, and (if it arrived) the partner's own receipt.
#
#   ./labs/s6/find_webhook.sh <correlation-id>
set -euo pipefail
cd "$(dirname "$0")/../.."

CID=${1:?usage: find_webhook.sh <correlation-id>}

echo "== our side of the story (app logs):"
docker compose logs app-blue app-green --no-log-prefix 2>/dev/null | grep -F "$CID" \
  | python3 -c 'import sys,json
for line in sys.stdin:
    try: e=json.loads(line); print(e["@timestamp"][11:23], e["message"])
    except Exception: pass'

echo
echo "== the delivery state (outbox):"
docker compose exec -T postgres psql -U ticketing -d ticketing -c \
  "select id, status, attempts, round(extract(epoch from now()-created_at)) as age_s
   from outbox where correlation_id = '$CID';"

echo "== the partner's side (partner-sink logs):"
docker compose logs partner-sink --no-log-prefix 2>/dev/null | grep -F "$CID" || echo "(nothing — it never arrived)"
