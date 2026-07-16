#!/usr/bin/env bash
# S3 offset ghost — asks for the drift-prone `offset` pagination parameter that
# S3 removed.
# Pins: it stays dead — 400 with a pointer at the cursor API, never a silent
# revival of page drift.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S3] offset ghost: the drift-prone pagination must stay dead..."
OFFSET_STATUS=$(curl -s -o /dev/null -w "%{http_code}" "$BASE/v1/events?limit=5&offset=10")
if [[ "$OFFSET_STATUS" == 400 ]]; then
  verdict "S3 offset ghost" 0 "offset param rejected with a 400 pointer"
else
  verdict "S3 offset ghost" 1 "offset param returned $OFFSET_STATUS — drift is back on the menu"
fi
exit ${_VERDICT_RC}
