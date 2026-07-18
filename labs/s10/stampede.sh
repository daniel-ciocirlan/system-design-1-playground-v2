#!/usr/bin/env bash
# The thundering herd, measured: expire ONE hot cache key while a crowd is
# reading it — every request misses at once, and every miss runs the full
# database load. cache_fills_total counts loader executions, so the number of
# fills caused by ONE expiry is the whole story:
#
#   naive cache-aside:   ~one fill PER CONCURRENT READER (the herd)
#   single-flight (S10-C): ~one fill per APP REPLICA (the fix; the cross-replica
#                          dedup door — a distributed lock — is named, not built)
#
#   ./labs/s10/stampede.sh          # CROWD=64 by default
#
# Two details make the herd honest on a fast dev host: the target is the
# BIGGEST on-sale event (a large seat map = a fill measured in tens of ms, so
# concurrent misses actually overlap), and the crowd comes from ONE
# `curl --parallel` process (per-request process spawns would stagger arrivals
# wider than the fill window and the herd would quietly not happen — measured).
set -euo pipefail
cd "$(dirname "$0")/../.."

BASE="${BASE:-http://localhost:8080}"
CROWD="${CROWD:-64}"

read -r EV <<<"$(docker compose exec -T postgres psql -U ticketing -d ticketing -Atc "
  select e.id from events e join seats s on s.event_id = e.id
  where e.status='ON_SALE' group by e.id order by count(*) desc limit 1")"

fills() { # sum of cache_fills_total across both app replicas
  local total=0 v
  for c in app-blue app-green; do
    v=$(docker compose exec -T "$c" curl -s localhost:8080/metrics \
        | awk '/^cache_fills_total/ {print $2}')
    total=$((total + ${v:-0}))
  done
  echo "$total"
}

echo "warming avail:$EV (the biggest on-sale seat map)..."
curl -s -o /dev/null "$BASE/v1/events/$EV/availability"
BEFORE=$(fills)

echo "expiring the key and unleashing $CROWD simultaneous readers..."
docker compose exec -T redis redis-cli del "avail:$EV" >/dev/null
CFG=$(mktemp)
for i in $(seq "$CROWD"); do
  printf 'url="%s/v1/events/%s/availability"\noutput="/dev/null"\n' "$BASE" "$EV" >> "$CFG"
done
# --parallel-immediate: open all connections NOW — without it curl waits on
# the first connection (hoping to multiplex) and the crowd arrives single-file
curl -sZ --parallel-immediate --parallel-max "$CROWD" -K "$CFG"
rm -f "$CFG"

AFTER=$(fills)
echo
echo "database loads caused by ONE key expiry under a crowd of $CROWD: $((AFTER - BEFORE))"
