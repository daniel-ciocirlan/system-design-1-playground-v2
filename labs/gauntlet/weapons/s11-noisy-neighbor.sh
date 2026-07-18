#!/usr/bin/env bash
# S11 noisy neighbor — one tenant blows past its request-rate budget with a
# sustained stampede at its own event (~15s).
# Pins: the hog is shed with 429s, another tenant's event still answers 200
# instantly throughout, and the per-tenant ledger names the hog.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S11] noisy neighbor: one tenant's stampede vs everyone else's p99 (~15s)..."
# two different organizers' events — the hog and the bystander
read -r EV11A ORG11A <<<"$("${PSQL[@]}" -F' ' -c "select id, organizer_id from events
  where status='ON_SALE' order by id limit 1")"
read -r EV11B ORG11B <<<"$("${PSQL[@]}" -F' ' -c "select id, organizer_id from events
  where status='ON_SALE' and organizer_id <> $ORG11A order by id limit 1")"
S11SHED0=$(curl -s "$BASE/metrics" | awk '/^tenant_shed_total/ {s+=$2} END {print s+0}')
# the stampede: enough tokenless reads at ONE tenant's event to exhaust its
# burst (2x tenant.max-rps per app process) and force sustained-rate shedding
CFG11=$(mktemp)
for i in $(seq 1400); do
  printf 'url="%s/v1/events/%s/availability"
output="/dev/null"
' "$BASE" "$EV11A" >> "$CFG11"
done
curl -sZ --parallel-immediate --parallel-max 64 -K "$CFG11" || true
rm -f "$CFG11"
S11SHED1=$(curl -s "$BASE/metrics" | awk '/^tenant_shed_total/ {s+=$2} END {print s+0}')
S11SHED=$((S11SHED1 - S11SHED0))
# the bystander, mid-stampede-aftermath: still instant, still 200
S11BT=$(curl -s -o /dev/null -w '%{http_code} %{time_total}' "$BASE/v1/events/$EV11B/availability")
S11BCODE=${S11BT%% *}; S11BTIME=${S11BT##* }
S11BOK=$(python3 -c "print(1 if float('$S11BTIME') < 0.5 else 0)")
# attribution: the per-tenant ledger knows who the hog was (awk, not grep —
# this host's ugrep mishandles brace patterns, and quoting braces is a trap)
S11ATTR=$(curl -s "$BASE/metrics" | awk -v t="org-$ORG11A" -F'"' \
  '$1 ~ /^tenant_http_requests_total/ && $2 == t {n++} END {print n+0}')
if [[ "$S11SHED" -gt 0 && "$S11BCODE" == 200 && "$S11BOK" == 1 && "$S11ATTR" -ge 1 ]]; then
  verdict "S11 noisy neighbor" 0 "$S11SHED requests shed from org-$ORG11A's stampede; org-$ORG11B answered 200 in ${S11BTIME}s; the ledger names the hog"
else
  verdict "S11 noisy neighbor" 1 "shed=$S11SHED (expect >0) bystander=$S11BCODE/${S11BTIME}s attr=$S11ATTR"
fi
exit ${_VERDICT_RC}
