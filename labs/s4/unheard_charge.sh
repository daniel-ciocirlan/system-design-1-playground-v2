#!/usr/bin/env bash
# S4 §7 — the unheard charge (registry #4). DEMO ONLY: this one does not get
# fixed here.
#
# The double charge happened because the CLIENT stopped listening. This happens
# because WE stop listening: the gateway is made slower than our own
# payment.timeout-ms (2000), so we hang up mid-charge and never learn the answer.
#
#   ./labs/s4/unheard_charge.sh
#
# It slows the gateway to 3000ms, books ONCE with a key, retries the SAME key,
# then prints both ledgers side by side and puts the knob back. Idempotency
# converts "charged twice" into "honestly unresolved" — and cannot resolve it.
set -euo pipefail
cd "$(dirname "$0")/../.."

BASE=${BASE_URL:-http://localhost:8080}
TOKEN=${PARTNER_TOKEN:-tk_live_tickethub_c8f2a9d4e61b7305}
PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

command -v jq >/dev/null || { echo "jq required"; exit 2; }
curl -sf "$BASE/ready" >/dev/null || { echo "app not ready at $BASE"; exit 2; }

# always put the gateway back, however this exits
trap './labs/s4/slow_gateway.sh >/dev/null 2>&1 || true' EXIT

read -r SECTION EVENT < <("${PSQL[@]}" -F' ' -c "
  select sec.id, sec.event_id from sections sec
  join events e on e.id = sec.event_id and e.status = 'ON_SALE'
  where sec.standing_capacity is not null
    and sec.standing_capacity - (select count(*) from standing_tickets st where st.section_id = sec.id) >= 1
  order by sec.id desc limit 1")
[[ -n "${SECTION:-}" ]] || { echo "no standing room left anywhere — reseed"; exit 2; }

KEY="unheard-$(date +%s)-$$"
BODY="{\"standing\": [{\"sectionId\": $SECTION, \"quantity\": 1}]}"

echo "making the gateway slower than OUR timeout (payment.timeout-ms = 2000)..."
./labs/s4/slow_gateway.sh 3000
echo
echo "one keyed booking — key $KEY"
CODE=$(curl -s -o /tmp/unheard.1 -w '%{http_code}' -X POST "$BASE/v1/events/$EVENT/bookings" \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: $KEY" \
  -H 'Content-Type: application/json' -d "$BODY")
echo "  attempt 1 -> $CODE $(jq -rc '.code // empty' /tmp/unheard.1)"

echo "  retrying the SAME key (this blocks for the bounded wait)..."
CODE2=$(curl -s -o /tmp/unheard.2 -w '%{http_code}' -X POST "$BASE/v1/events/$EVENT/bookings" \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: $KEY" \
  -H 'Content-Type: application/json' -d "$BODY")
echo "  attempt 2 -> $CODE2 $(jq -rc '.code // empty' /tmp/unheard.2)"

BID=$("${PSQL[@]}" -c "
  select b.id from bookings b
  join partners p on p.customer_id = b.customer_id
  where b.status = 'PENDING'
    and not exists (select 1 from payments where booking_id = b.id)
  order by b.id desc limit 1")

echo
echo "=============== LEDGER 1: what WE know ==============="
if [[ -n "${BID:-}" ]]; then
  "${PSQL[@]}" -c "
    select 'booking ' || id || ': ' || status || ', ' || total_minor_units || ' minor units'
      from bookings where id = $BID
    union all
    select 'payment rows on booking ' || $BID || ': ' || count(*)::text from payments where booking_id = $BID
    union all
    select 'idempotency key rows (held, not completed): ' || count(*)::text
      from idempotency_keys where key = '$KEY' and status_code is null"
else
  echo "  no PENDING-without-payment booking found — did the charge come back in time?"
fi

echo
echo "=============== LEDGER 2: what the GATEWAY knows ==============="
docker compose logs payment-sim 2>/dev/null | grep -i "booking-${BID:-none}" | tail -3 \
  || echo "  (no line for booking-${BID:-none} — check: docker compose logs payment-sim | tail)"

echo
echo "Two ledgers, one truth missing. We say PENDING with no payment row; the"
echo "gateway says the charge SUCCEEDED. Nothing in this system can reconcile"
echo "them — idempotency turned 'charged twice' into 'honestly unresolved'."
echo "Resolving unknowns is reconciliation, and reconciliation is the next station."
echo
echo "(gateway knob restored)"
