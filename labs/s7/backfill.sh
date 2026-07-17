#!/usr/bin/env bash
# The online backfill (expand phase): move full_name into first_name/last_name in
# small batches with a breather between them — the data migrates while the system
# serves. Idempotent: rows already backfilled are skipped, so it can die and rerun.
#
# why batches + sleep: one big UPDATE holds row locks and bloats WAL for the whole
# table at once; 5,000-row bites keep every lock window and WAL burst tiny, and
# the sleep hands the disk and the replication stream back to the live traffic.
#
#   ./labs/s7/backfill.sh [batch-size] [sleep-seconds]
set -euo pipefail
cd "$(dirname "$0")/../.."

BATCH=${1:-5000}
NAP=${2:-0.05}
PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

if [[ "$("${PSQL[@]}" -c "select count(*) from information_schema.columns
        where table_name='customers' and column_name='full_name'")" == 0 ]]; then
  echo "already contracted: customers.full_name no longer exists — nothing to backfill"
  exit 0
fi

TOTAL=$("${PSQL[@]}" -c "select count(*) from customers where first_name is null")
echo "backfilling $TOTAL rows in batches of $BATCH..."
DONE=0
while true; do
  MOVED=$("${PSQL[@]}" -c "
    with batch as (
        select id from customers where first_name is null limit $BATCH for update skip locked
    )
    update customers c
    set first_name = split_part(c.full_name, ' ', 1),
        last_name  = coalesce(nullif(substr(c.full_name, length(split_part(c.full_name, ' ', 1)) + 2), ''),
                              split_part(c.full_name, ' ', 1))
    from batch where c.id = batch.id
    returning 1" | wc -l)
  DONE=$((DONE + MOVED))
  [[ "$MOVED" == 0 ]] && break
  echo -ne "  $DONE/$TOTAL\r"
  sleep "$NAP"
done
echo
echo "backfill complete: $("${PSQL[@]}" -c 'select count(*) from customers where first_name is null') rows still null (must be 0)"
