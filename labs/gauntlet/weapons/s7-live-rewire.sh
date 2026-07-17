#!/usr/bin/env bash
# S7 live rewire — rolling-restarts both replicas through a real deploy while a
# client hammers the read paths and never stops (~40s).
# Pins: zero failed requests across the whole rewire, and the expand/contract
# schema contract holds (the dropped `full_name` column stays gone).
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S7] live rewire: rolling-restart both replicas while requests never stop (~40s)..."
S7LOG=$(mktemp)
( while true; do
    curl -s -o /dev/null -w "%{http_code}\n" --max-time 5 "$BASE/v1/events?limit=5" >> "$S7LOG"
    curl -s -o /dev/null -w "%{http_code}\n" --max-time 5 "$BASE/v1/events/3/availability" >> "$S7LOG"
    sleep 0.1
  done ) &
S7BG=$!
./deploy.sh --restart >/dev/null 2>&1
sleep 1; kill "$S7BG" 2>/dev/null; wait "$S7BG" 2>/dev/null
S7TOTAL=$(grep -c . "$S7LOG" || true)
S7BAD=$(grep -cv '^200$' "$S7LOG" || true)
S7CONTRACT=$("${PSQL[@]}" -c "select count(*) from information_schema.columns
                              where table_name='customers' and column_name='full_name'")
if [[ "$S7BAD" == 0 && "$S7TOTAL" -ge 50 && "$S7CONTRACT" == 0 ]]; then
  verdict "S7 live rewire" 0 "$S7TOTAL requests across a full rolling restart, 0 failures; contract holds (full_name gone)"
else
  verdict "S7 live rewire" 1 "total=$S7TOTAL non-200=$S7BAD full_name_columns=$S7CONTRACT"
fi
rm -f "$S7LOG"
exit ${_VERDICT_RC}
