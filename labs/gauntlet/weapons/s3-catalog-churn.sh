#!/usr/bin/env bash
# S3 catalog churn — walks the catalog with cursor pagination while a churn
# script rewrites it underneath (concurrent inserts + deletes).
# Pins: the walk stays exact-once; no row seen twice, none skipped.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S3] catalog churn: cursor walk while the catalog rewrites itself..."
TICK_MS=150 ./labs/s3/churn.sh > /dev/null 2>&1 &
CHURN=$!
sleep 1
WALK=$(PAGE=10 PAUSE_MS=100 ./labs/s3/walk.sh cursor 2>&1 | tail -1)
kill "$CHURN" 2>/dev/null; wait "$CHURN" 2>/dev/null
"${PSQL[@]}" -c "delete from events where name like 'DRIFT-%'" >/dev/null
if grep -q "exact-once" <<<"$WALK"; then
  verdict "S3 catalog churn" 0 "cursor walk exact-once under concurrent inserts+deletes"
else
  verdict "S3 catalog churn" 1 "$WALK"
fi
exit ${_VERDICT_RC}
