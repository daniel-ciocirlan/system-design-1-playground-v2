#!/usr/bin/env bash
# S8 stampede — one login honored by every replica (round-robin, no stickiness),
# then a fresh drop hit by 64 simultaneous grabs at 16 seats.
# Pins: 12/12 authenticated reads across replicas; 201s and 409s only, zero 5xx,
# zero anomalies afterwards.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S8] stampede: one login, every replica; then 64 simultaneous grabs at a fresh drop..."
TOKEN=$(customer_token)

S8OK=0
for i in $(seq 1 12); do
  CODE=$(curl -s -o /dev/null -w "%{http_code}" -H "Authorization: Bearer $TOKEN" "$BASE/v1/auth/me")
  [[ "$CODE" == 200 ]] && S8OK=$((S8OK+1))
done
./labs/s8/drop_event.sh >/dev/null
DROP=$("${PSQL[@]}" -c "select id from events where name = 'THE DROP'")
SEATS8=$(curl -s "$BASE/v1/events/$DROP/availability" \
  | jq -r '[.sections[]|select(.kind=="SEATED").rows[].seats[]|select(.status=="AVAILABLE")][0:16][].id' | tr '\n' ' ')
# FIX (portability): `shuf` is GNU coreutils-only — shuffle_lines() is the awk
# equivalent from common.sh.
S8STATUSES=$(for s in $SEATS8; do for n in 1 2 3 4; do echo "$s"; done; done | shuffle_lines | xargs -P 32 -I{} bash -c \
  "curl -s -o /dev/null -w '%{http_code}\n' -X POST '$BASE/v1/events/$DROP/bookings' \
     -H 'Authorization: Bearer $PARTNER_TOKEN' -H 'Content-Type: application/json' \
     -d '{\"seatIds\": [{}]}'")
S8_201=$(grep -c '^201$' <<<"$S8STATUSES" || true)
S8_409=$(grep -c '^409$' <<<"$S8STATUSES" || true)
S8_5XX=$(grep -c '^5' <<<"$S8STATUSES" || true)
S8ANOM=$("${PSQL[@]}" -f - < labs/s2/anomalies.sql | grep -c . || true)
if [[ "$S8OK" == 12 && "$S8_201" == 16 && "$S8_5XX" == 0 && "$S8ANOM" == 0 ]]; then
  verdict "S8 stampede" 0 "12/12 auth across replicas; 64 grabs at 16 seats: ${S8_201}x201 ${S8_409}x409, zero 5xx, zero anomalies"
else
  verdict "S8 stampede" 1 "auth=$S8OK/12 201s=$S8_201(exp 16) 5xx=$S8_5XX anomalies=$S8ANOM"
fi
exit ${_VERDICT_RC}
