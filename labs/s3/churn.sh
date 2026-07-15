#!/usr/bin/env bash
# Catalog churn: the write load that exposes offset drift.
#
# Ticks alternate in phases of 5: insert five DRIFT events whose starts_at lands
# INSIDE the existing ordering (not appended at the end — drift only happens when
# rows land ahead of a reader's position), then delete five of them. Phases matter:
# an insert and a delete in the same instant cancel each other's shift, so mixing
# them tick-by-tick produces little net drift. Sustained inserts shift offset pages
# right (duplicates); sustained deletes shift them left (skips). Seeded events are
# never touched.
#
#   ./labs/s3/churn.sh            # ~5 inserts+deletes/sec until Ctrl-C
#   TICK_MS=50 ./labs/s3/churn.sh # faster churn
#
# Clean up afterwards:
#   docker compose exec -T postgres psql -U ticketing -d ticketing \
#     -c "delete from events where name like 'DRIFT-%'"
set -euo pipefail
cd "$(dirname "$0")/../.."

TICK_MS=${TICK_MS:-200}
PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

echo "churning the catalog every ${TICK_MS}ms (Ctrl-C to stop)..."
n=0
while true; do
  n=$((n + 1))
  if (( (n / 5) % 2 == 0 )); then
    "${PSQL[@]}" <<SQL
insert into events (organizer_id, venue_id, name, starts_at, status)
select organizer_id, venue_id, 'DRIFT-$n',
       -- uniform position inside the current starts_at range = lands mid-ordering
       (select min(starts_at) from events)
         + random() * ((select max(starts_at) from events) - (select min(starts_at) from events)),
       'ON_SALE'
from events order by random() limit 1;
SQL
  else
    "${PSQL[@]}" -c "delete from events where id = (select id from events where name like 'DRIFT-%' order by id limit 1)"
  fi
  if (( n % 25 == 0 )); then echo "  $n churn ticks"; fi
  sleep "$(awk "BEGIN{print ${TICK_MS}/1000}")"
done
