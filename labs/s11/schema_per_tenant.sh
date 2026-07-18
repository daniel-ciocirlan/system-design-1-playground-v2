#!/usr/bin/env bash
# Branch (b): schema-per-tenant, demonstrated honestly. Copies MEGACORP's data
# into its own Postgres SCHEMA and then measures what that buys — and what it
# doesn't:
#
#   1. mechanics    — copy + row counts + checksums (cheap, minutes)
#   2. blast radius — an ACCESS EXCLUSIVE lock (a migration, a mistake) in the
#                     tenant schema leaves everyone else's tables untouched;
#                     per-tenant pg_dump becomes one flag
#   3. the non-fix  — the tenant's heavy work (an analytics report over their
#                     schema) still runs on the SAME engine: shared CPU, shared
#                     buffer pool, shared WAL. Tenant B's bookings pay for it.
#
# Schema isolation is a MANAGEMENT boundary, not a PERFORMANCE boundary.
# The performance boundary is branch (c): a separate database (see migrate_tenant.sh).
#
#   ./labs/s11/schema_per_tenant.sh     # needs make_tenant.sh run first
set -uo pipefail
cd "$(dirname "$0")/../.."

PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)
BASE="${BASE:-http://localhost:8080}"

ORG=$("${PSQL[@]}" -c "select id from organizers where name = 'MEGACORP'")
[ -n "$ORG" ] || { echo "run ./labs/s11/make_tenant.sh first"; exit 1; }

echo "== 1. mechanics: copy MEGACORP (org $ORG) into schema tenant_megacorp =="
"${PSQL[@]}" <<SQL >/dev/null
drop schema if exists tenant_megacorp cascade;
create schema tenant_megacorp;
create table tenant_megacorp.events        as select * from events        where organizer_id = $ORG;
create table tenant_megacorp.pricing_tiers as select * from pricing_tiers where event_id in (select id from tenant_megacorp.events);
create table tenant_megacorp.sections      as select * from sections      where event_id in (select id from tenant_megacorp.events);
create table tenant_megacorp.seats         as select * from seats         where event_id in (select id from tenant_megacorp.events);
create table tenant_megacorp.bookings      as select * from bookings      where event_id in (select id from tenant_megacorp.events);
create table tenant_megacorp.payments      as select * from payments      where booking_id in (select id from tenant_megacorp.bookings);
SQL

for t in events seats bookings payments; do
  SRC=$("${PSQL[@]}" -c "select count(*) || ' rows, md5 ' || coalesce(md5(string_agg(id::text, ',' order by id)), '-') from ${t} where ${t}.id in (select id from tenant_megacorp.${t})")
  CPY=$("${PSQL[@]}" -c "select count(*) || ' rows, md5 ' || coalesce(md5(string_agg(id::text, ',' order by id)), '-') from tenant_megacorp.${t}")
  MARK=$([ "$SRC" = "$CPY" ] && echo "MATCH" || echo "MISMATCH")
  printf '  %-10s %s | copy: %s  [%s]\n' "$t" "$SRC" "$CPY" "$MARK"
done

echo
echo "== 2. blast radius: an ACCESS EXCLUSIVE lock in the tenant schema =="
# hold the kind of lock a botched migration holds — on THEIR seats table
docker compose exec -T postgres psql -U ticketing -d ticketing -qtA \
  -c "begin; lock table tenant_megacorp.seats in access exclusive mode; select pg_sleep(3); commit;" >/dev/null &
LOCKPID=$!
sleep 0.5
T=$( { time "${PSQL[@]}" -c "select count(*) from seats" >/dev/null; } 2>&1 | awk '/real/ {print $2}')
echo "  shared public.seats answered in $T while tenant_megacorp.seats was exclusively locked"
wait "$LOCKPID" 2>/dev/null
DUMP=$(docker compose exec -T postgres pg_dump -U ticketing -n tenant_megacorp ticketing | wc -c)
echo "  per-tenant backup is now one flag: pg_dump -n tenant_megacorp -> $DUMP bytes"

echo
echo "== 3. the non-fix: the tenant's heavy report, same engine =="
# Probe with tenant B's REAL load profile (neighbor.js, spike off) — a single
# sequential request dodges CPU contention (the scheduler favors short
# interactive work over CPU-bound hogs); interference lives in the queueing.
b_leg() { # 30s of tenant B's steady load; prints "availability_p95/p99 booking_p95/p99"
  SPIKE_RPS=0 A_EVENT=0 K6_SCRIPT=neighbor.js K6_DURATION=30s \
    docker compose --profile load run --rm k6 2>/dev/null \
    | awk '/name:b_availability/ {a=$0} /name:b_booking/ {b=$0}
           END {match(a,/p\(95\)=[^ ]+/); a95=substr(a,RSTART+6,RLENGTH-6);
                match(a,/p\(99\)=[^ ]+/); a99=substr(a,RSTART+6,RLENGTH-6);
                match(b,/p\(95\)=[^ ]+/); b95=substr(b,RSTART+6,RLENGTH-6);
                match(b,/p\(99\)=[^ ]+/); b99=substr(b,RSTART+6,RLENGTH-6);
                print a95"/"a99, b95"/"b99}'
}

echo "  tenant B (30s, engine quiet)..."
read -r QUIET_A QUIET_B <<<"$(b_leg)"
echo "    availability p95/p99: $QUIET_A | booking p95/p99: $QUIET_B"

# MEGACORP's side workload: a real OLTP storm in THEIR OWN schema (pgbench,
# the canonical one). Reads alone get scheduled around; a WRITE workload
# cannot be — every commit queues on the same WAL fsync as tenant B's money.
echo "  (initializing MEGACORP's side workload: pgbench -s 10 in their schema...)"
docker compose exec -T -e PGOPTIONS="-c search_path=tenant_megacorp" postgres \
  pgbench -U ticketing -i -s 10 -q ticketing >/dev/null 2>&1
docker compose exec -T -e PGOPTIONS="-c search_path=tenant_megacorp" postgres \
  pgbench -U ticketing -c 16 -j 4 -T 50 ticketing >/dev/null 2>&1 &
PGB=$!
sleep 3
echo "  tenant B (30s, during MEGACORP's OLTP storm — 16 clients in THEIR schema)..."
read -r HOT_A HOT_B <<<"$(b_leg)"
wait "$PGB" 2>/dev/null
echo "    availability p95/p99: $HOT_A | booking p95/p99: $HOT_B"
echo
echo "  verdict: their schema, their tables, their transactions — OUR engine, OUR"
echo "  WAL, OUR fsync queue. Schema isolation contains locks, migrations, and"
echo "  backups; it does not contain the engine's shared physics."

"${PSQL[@]}" -c "drop schema tenant_megacorp cascade" >/dev/null
echo "  (schema dropped — this branch was a demonstration, not a destination)"
