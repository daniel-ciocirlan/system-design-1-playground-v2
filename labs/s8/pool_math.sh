#!/usr/bin/env bash
# The pool-math wall: every replica brings its own connection pool, and postgres
# has max_connections=100. 8 replicas x pool 16 = 128 demands on a 100-seat
# database — and the failure is NASTIER than a crash: Hikari fills pools lazily,
# so every replica boots "healthy" while the pools silently race for the budget
# and divide the shortage by lottery. The refusals land on whoever asks next —
# including YOU, the operator, trying to psql in and see what's wrong.
#
#   docker compose -f docker-compose.yml -f labs/s8/compose.scale.yml up -d
#   ./labs/s8/pool_math.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

COMPOSE=(docker compose -f docker-compose.yml -f labs/s8/compose.scale.yml)
APPS=(app-blue app-green app-3 app-4 app-5 app-6 app-7 app-8)
PROPS=config/docker.properties
BACKUP=$(mktemp)

cp "$PROPS" "$BACKUP"
restore() { cat "$BACKUP" > "$PROPS"; rm -f "$BACKUP"; }   # cat > : same inode, mounts stay valid
trap restore EXIT

echo "== the greedy version: db.pool-size=16 on all 8 replicas (8 x 16 = 128 > 100)"
sed 's/^db.pool-size=.*/db.pool-size=16/' "$BACKUP" > "$PROPS".tmp && cat "$PROPS".tmp > "$PROPS" && rm "$PROPS".tmp
grep -q "^db.pool-size=" "$PROPS" || echo "db.pool-size=16" >> "$PROPS"
"${COMPOSE[@]}" up -d --force-recreate "${APPS[@]}" >/dev/null 2>&1 || true
echo "-- every replica boots 'healthy' (lazy pool fill); give the lottery a minute..."
sleep 60

echo "-- what each replica's pool actually got (ask THEIR /metrics, not the LB's):"
TOTAL=0
for r in "${APPS[@]}"; do
  GOT=$("${COMPOSE[@]}" exec -T "$r" curl -s localhost:8080/metrics 2>/dev/null \
        | awk '/^db_pool_connections/ {sum += $2} END {print sum+0}')
  echo "   $r: $GOT of 16"
  TOTAL=$((TOTAL + GOT))
done
echo "   total: $TOTAL — the shortage was divided by lottery, not by design"
echo "-- and the operator's own psql:"
"${COMPOSE[@]}" exec -T postgres psql -U ticketing -d ticketing -qtA -c "select 1" 2>&1 | head -1
echo "-- refusals in the app logs:"
"${COMPOSE[@]}" logs "${APPS[@]}" --since 3m --no-log-prefix 2>/dev/null \
  | grep -ciE "too many clients|connection is not available" || true

echo
echo "== the math version: db.pool-size=10 (8 x 10 = 80 <= 100 - headroom)"
restore; cp "$PROPS" "$BACKUP"
"${COMPOSE[@]}" up -d --force-recreate "${APPS[@]}" >/dev/null 2>&1
sleep 30
OK=0
for r in "${APPS[@]}"; do
  "${COMPOSE[@]}" exec -T "$r" curl -fsS http://localhost:8080/ready >/dev/null 2>&1 && OK=$((OK+1))
done
echo "-- replicas ready: $OK/8; operator's psql: $("${COMPOSE[@]}" exec -T postgres psql -U ticketing -d ticketing -qtA -c 'select 1' 2>&1 | head -1)"
echo "-- the rule, in one line: replicas x pool-size <= max_connections - headroom (8 x 10 = 80; 20 spare for ops, migrations, and YOU at 3am)"