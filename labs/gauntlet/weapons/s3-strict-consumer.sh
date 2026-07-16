#!/usr/bin/env bash
# S3 strict consumer — runs partner-sim, an unforgiving client that audits every
# response shape published in docs/api.md.
# Pins: the whole documented contract still holds, field by field.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S3] strict consumer: partner-sim audits every shape in docs/api.md..."
if PARTNER_OUT=$(node labs/partner-sim/partner-sim.mjs 2>&1); then
  verdict "S3 strict consumer" 0 "$(tail -1 <<<"$PARTNER_OUT")"
else
  verdict "S3 strict consumer" 1 "$(grep -m1 "VIOLATION\|UNEXPECTED" <<<"$PARTNER_OUT" || tail -1 <<<"$PARTNER_OUT")"
fi
exit ${_VERDICT_RC}
