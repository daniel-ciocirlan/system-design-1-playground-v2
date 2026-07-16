#!/usr/bin/env bash
# S4 — the retry storm, in the open.
#
# N simultaneous requests carrying ONE Idempotency-Key for ONE intent. This is
# the shell version of IdempotencyIT.sixteenSimultaneousRequestsWithOneKey
# ExecuteExactlyOnce — the same question, asked where you can watch the answer:
#
#   does the key claim serialize the storm into a SINGLE execution,
#   and does every loser get the winner's bytes back?
#
# Widen the interesting window first — the losers only have something to wait
# FOR while the winner is still talking to the gateway:
#
#   ./labs/s4/slow_gateway.sh 1500
#   ./labs/s4/retry_storm.sh          # 8 simultaneous
#   ./labs/s4/retry_storm.sh 16
#   ./labs/s4/slow_gateway.sh         # put the gateway back
#
# Watch the elapsed column: the winner takes ~gateway latency, and the losers
# take the SAME time — they are parked, waiting for an outcome that isn't theirs.
set -euo pipefail
cd "$(dirname "$0")/../.."

N=${1:-8}
BASE=${BASE_URL:-http://localhost:8080}
TOKEN=${PARTNER_TOKEN:-tk_live_tickethub_c8f2a9d4e61b7305}
PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

command -v jq >/dev/null || { echo "jq required"; exit 2; }
curl -sf "$BASE/ready" >/dev/null || { echo "app not ready at $BASE — docker compose up -d && ./gradlew seed"; exit 2; }

# one intent: 1 standing ticket in a section that still has room. Standing on
# purpose — a SEATED intent would collide on the seat's unique index and give us
# S2's answer instead of S4's (gotcha 5).
read -r SECTION EVENT < <("${PSQL[@]}" -F' ' -c "
  select sec.id, sec.event_id from sections sec
  join events e on e.id = sec.event_id and e.status = 'ON_SALE'
  where sec.standing_capacity is not null
    and sec.standing_capacity - (select count(*) from standing_tickets st where st.section_id = sec.id) >= 1
  order by sec.id desc limit 1")
[[ -n "${SECTION:-}" ]] || { echo "no standing room left anywhere — reseed (docker compose down -v; up -d; ./gradlew seed)"; exit 2; }

KEY="storm-$(date +%s)-$$"
BODY="{\"standing\": [{\"sectionId\": $SECTION, \"quantity\": 1}]}"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

echo "$N simultaneous requests — ONE key, ONE intent"
echo "  key:    $KEY"
echo "  intent: 1 standing ticket, section $SECTION, event $EVENT"
echo

for i in $(seq 1 "$N"); do
  (
    # curl measures the round trip itself — `date +%s%N` is GNU-only and prints
    # a literal N on macOS (recorded lab defect, S4 dry-run).
    METRICS=$(curl -s -o "$OUT/body.$i" -D "$OUT/hdr.$i" -w '%{http_code} %{time_total}' \
      -X POST "$BASE/v1/events/$EVENT/bookings" \
      -H "Authorization: Bearer $TOKEN" \
      -H "Idempotency-Key: $KEY" \
      -H 'Content-Type: application/json' -d "$BODY")
    CODE=${METRICS%% *}
    MS=$(awk -v t="${METRICS##* }" 'BEGIN { printf "%.0f", t * 1000 }')
    REPLAYED=no
    grep -qi '^idempotency-replayed: *true' "$OUT/hdr.$i" && REPLAYED=yes
    printf '  request %-3s status %s  %6sms  replayed=%s\n' "$i" "$CODE" "$MS" "$REPLAYED"
  ) &
done
wait

echo
echo "--- what the callers agree on ---"
DISTINCT_BODIES=$(cat "$OUT"/body.* | sort -u | wc -l | tr -d ' ')
BOOKING_IDS=$(cat "$OUT"/body.* | jq -r '.bookingId // empty' | sort -un | tr '\n' ' ')
# -l and -c together are mutually exclusive and give nonsense (recorded defect):
# count FILES that match, not matches.
REPLAYS=$(grep -il '^idempotency-replayed: *true' "$OUT"/hdr.* 2>/dev/null | wc -l | tr -d ' ')
echo "  distinct response bodies : $DISTINCT_BODIES   (1 = every caller got the SAME bytes)"
echo "  distinct bookingIds      : ${BOOKING_IDS:-none}"
echo "  responses marked replayed: $REPLAYS of $N"

BID=$(cat "$OUT"/body.* | jq -r '.bookingId // empty' | head -1)
if [[ -n "$BID" ]]; then
  echo
  echo "--- what the database says (the only vote that counts) ---"
  "${PSQL[@]}" -c "
    select 'bookings created for this event in the last 2 min' as fact,
           count(*)::text as n
      from bookings b
      join partners p on p.customer_id = b.customer_id
     where b.event_id = $EVENT and b.created_at > now() - interval '2 minutes'
    union all
    select 'SUCCEEDED payments on booking $BID', count(*)::text
      from payments where booking_id = $BID and status = 'SUCCEEDED'
    union all
    select 'standing tickets issued to booking $BID', count(*)::text
      from standing_tickets where booking_id = $BID
    union all
    select 'idempotency key rows for this key', count(*)::text
      from idempotency_keys where key = '$KEY'"
fi

echo
if [[ "$DISTINCT_BODIES" == 1 && -n "$BID" ]]; then
  echo "VERDICT: $N callers, one execution, one set of bytes. The storm collapsed to a single intent."
else
  echo "VERDICT: FAILED — $DISTINCT_BODIES distinct bodies, bookingIds: ${BOOKING_IDS:-none}."
  echo "         Expected exactly one. Something is executing the intent more than once."
  exit 1
fi
