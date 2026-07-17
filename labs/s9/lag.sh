#!/usr/bin/env bash
# The replication-lag knob. Sets recovery_min_apply_delay on the replica: WAL
# still ARRIVES immediately (it is received and flushed), but the replica waits
# this long before APPLYING each commit — honest, adjustable staleness without a
# proxy in the middle.
#
#   ./labs/s9/lag.sh 5s     # every read from the replica is now >=5s stale
#   ./labs/s9/lag.sh off    # replica applies as fast as it can again
#
# The setting is reloadable (no restart): appended to postgresql.auto.conf and
# picked up by pg_ctl reload.
set -euo pipefail
cd "$(dirname "$0")/../.."

DELAY="${1:?usage: lag.sh <delay, e.g. 5s | off>}"
[ "$DELAY" = "off" ] && DELAY=0

docker compose exec -T -u postgres postgres-replica bash -ec "
  sed -i '/^recovery_min_apply_delay/d' \"\$PGDATA/postgresql.auto.conf\"
  echo \"recovery_min_apply_delay = '$DELAY'\" >> \"\$PGDATA/postgresql.auto.conf\"
  pg_ctl reload -D \"\$PGDATA\" >/dev/null
"

echo -n "replica recovery_min_apply_delay = "
docker compose exec -T postgres-replica psql -U ticketing -d ticketing -Atc \
  "show recovery_min_apply_delay"
echo -n "primary sees replay lag         = "
docker compose exec -T postgres psql -U ticketing -d ticketing -Atc \
  "select coalesce(max(replay_lag)::text, 'n/a (no traffic yet)') from pg_stat_replication"
