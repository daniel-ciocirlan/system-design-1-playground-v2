#!/usr/bin/env bash
# Fire N truly SIMULTANEOUS bookings at one target — the deterministic race trigger.
# (A steady request rate almost never lands two claims inside the ~3ms window;
#  a synchronized burst does it on the first try.)
#
# Usage:
#   ./labs/s2/burst.sh seat     <eventId> <seatId>       [N=30]
#   ./labs/s2/burst.sh standing <eventId> <sectionId>    [N=30]  (quantity 2 each)
#
# Prints the HTTP status distribution. Check the damage afterwards:
#   docker compose exec -T postgres psql -U ticketing -d ticketing -f - < labs/s2/anomalies.sql
set -euo pipefail

MODE=$1; EVENT=$2; TARGET=$3; N=${4:-30}
BASE=${BASE_URL:-http://localhost:8080}

TOKEN=$(curl -s -X POST "$BASE/v1/auth/login" -H 'Content-Type: application/json' \
  -d '{"email":"ada@example.com","password":"demo"}' | python3 -c "import json,sys; print(json.load(sys.stdin)['token'])")

if [ "$MODE" = "seat" ]; then
  BODY="{\"seatIds\":[$TARGET]}"
else
  BODY="{\"standing\":[{\"sectionId\":$TARGET,\"quantity\":2}]}"
fi

echo "firing $N simultaneous '$MODE' bookings at event $EVENT, target $TARGET ..."
seq 1 "$N" | xargs -P "$N" -I{} curl -s -o /dev/null -w '%{http_code}\n' \
  -X POST "$BASE/v1/events/$EVENT/bookings" \
  -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" \
  -d "$BODY" | sort | uniq -c
