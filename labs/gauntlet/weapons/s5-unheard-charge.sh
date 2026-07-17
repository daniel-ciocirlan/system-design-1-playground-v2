#!/usr/bin/env bash
# S5 unheard charge — slows the payment gateway past our own timeout, so the
# money moves but the answer never arrives and the booking is left PENDING.
# Pins: the reconciler settles it from the gateway's own ledger — CONFIRMED,
# with the payment row backfilled, and no lost money.
set -uo pipefail
cd "$(dirname "$0")/../../.."
source labs/gauntlet/common.sh
require_tools

log "[S5] unheard charge: gateway outlives our timeout; the reconciler must settle it..."
curl -s -X POST "$GATEWAY/admin/knobs" \
  -H 'Content-Type: application/json' -d '{"latencyMs": 3000}' >/dev/null
# FIX (portability): was `$(date +%s%N)` — GNU-only.
UKEY="gauntlet-unheard-$(gkey_suffix)"
read -r SEC5 EV5 < <("${PSQL[@]}" -F' ' -c "
  select sec.id, sec.event_id from sections sec
  join events e on e.id = sec.event_id and e.status = 'ON_SALE'
  where sec.standing_capacity is not null
    and sec.standing_capacity - (select count(*) from standing_tickets st where st.section_id = sec.id) >= 1
  order by sec.id desc limit 1")
UNSTATUS=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE/v1/events/$EV5/bookings" \
  -H "Authorization: Bearer $PARTNER_TOKEN" -H "Idempotency-Key: $UKEY" \
  -H 'Content-Type: application/json' -d "{\"standing\": [{\"sectionId\": $SEC5, \"quantity\": 1}]}")
curl -s -X POST "$GATEWAY/admin/knobs" \
  -H 'Content-Type: application/json' -d '{"latencyMs": 100}' >/dev/null
UBOOKING=$("${PSQL[@]}" -c "select id from bookings order by id desc limit 1")
log "  ... booking $UBOOKING PENDING (got $UNSTATUS); waiting for reconciliation (~17s)..."
sleep 18
read -r USTATUS UPAY < <("${PSQL[@]}" -F' ' -c \
  "select b.status, (select count(*) from payments p where p.booking_id=b.id and p.status='SUCCEEDED')
   from bookings b where b.id = $UBOOKING")
if [[ "$UNSTATUS" == 502 && "$USTATUS" == "CONFIRMED" && "$UPAY" == 1 ]]; then
  verdict "S5 unheard charge" 0 "booking $UBOOKING: 502 -> reconciled CONFIRMED, payment row backfilled"
else
  verdict "S5 unheard charge" 1 "got $UNSTATUS; booking $UBOOKING status=$USTATUS payments=$UPAY"
fi
exit ${_VERDICT_RC}
