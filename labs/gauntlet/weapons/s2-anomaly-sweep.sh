#!/usr/bin/env bash
# S2 anomaly sweep — re-runs the detector queries that once found 664
# double-sold seats and oversold sections across the whole catalog.
# Pins: they return zero rows.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S2] anomaly sweep: the detector queries that once found 664 double-sells..."
ANOMALIES=$("${PSQL[@]}" -f - < labs/s2/anomalies.sql | grep -c . || true)
if [[ "$ANOMALIES" == 0 ]]; then
  verdict "S2 anomaly sweep" 0 "0 double-sold seats, 0 oversold sections"
else
  verdict "S2 anomaly sweep" 1 "$ANOMALIES anomaly row(s) — run labs/s2/anomalies.sql to see them"
fi
exit ${_VERDICT_RC}
