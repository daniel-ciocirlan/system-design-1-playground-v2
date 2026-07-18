#!/usr/bin/env bash
# Branch (c): db-per-tenant — the extraction, as an OPERATION with a runbook.
# Moves MEGACORP's data plane into postgres-tenant-a and flips the routing
# table. The control plane (customers, sessions, partner auth, the event
# directory) stays shared; references from tenant data to it become SOFT
# (the FKs are dropped — a foreign key cannot cross a database).
#
#   ./labs/s11/migrate_tenant.sh              # extract MEGACORP
#   ./labs/s11/migrate_tenant.sh --rollback   # un-route (see the warning below)
#
# ROLLBACK IS SAFE ONLY UNTIL THE FIRST TENANT-SIDE WRITE. After cutover, new
# bookings land in the tenant database; un-routing makes them unreachable (the
# API "loses" them until you re-route). Same one-way-door as every data
# migration: rehearse the rollback BEFORE taking writes, not after.
set -euo pipefail
cd "$(dirname "$0")/../.."

SHARED=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)
TENANT=(docker compose exec -T postgres-tenant-a psql -U ticketing -d ticketing -qtA)
CONF=config/docker.properties

ORG=$("${SHARED[@]}" -c "select id from organizers where name = 'MEGACORP'")
[ -n "$ORG" ] || { echo "run ./labs/s11/make_tenant.sh first"; exit 1; }

restart_apps() {
  docker compose restart app-blue app-green >/dev/null 2>&1
  until curl -sf localhost:8080/ready >/dev/null; do sleep 1; done
}

if [ "${1:-}" = "--rollback" ]; then
  ORPHANS=$("${TENANT[@]}" -c "select count(*) from bookings" 2>/dev/null || echo 0)
  python3 - "$ORG" <<'EOF'
import sys
org = sys.argv[1]
lines = [l for l in open('config/docker.properties')
         if not l.startswith(f'tenant.route.{org}=')]
open('config/docker.properties', 'w').writelines(lines)  # rewrite-in-place: same inode
EOF
  restart_apps
  echo "rolled back: org $ORG un-routed; apps serve MEGACORP from the SHARED plane again"
  echo "WARNING: $ORPHANS booking rows in postgres-tenant-a are now unreachable"
  echo "         (any made after cutover do not exist on the shared plane)"
  exit 0
fi

echo "== extracting MEGACORP (org $ORG) to postgres-tenant-a =="

# --- 1. quiesce: migrate a QUIET tenant or don't migrate ---------------------
PENDING=$("${SHARED[@]}" -c "select count(*) from bookings b join events e on e.id=b.event_id
  where e.organizer_id=$ORG and b.status='PENDING'")
ACTIVE=$("${SHARED[@]}" -c "select count(*) from holds h join events e on e.id=h.event_id
  where e.organizer_id=$ORG and h.status='ACTIVE'")
OUTBOX=$("${SHARED[@]}" -c "select count(*) from outbox where status='PENDING'")
if [ "$PENDING" != 0 ] || [ "$ACTIVE" != 0 ] || [ "$OUTBOX" != 0 ]; then
  echo "ABORT: tenant is not quiet (pending bookings=$PENDING, active holds=$ACTIVE, outbox pending=$OUTBOX)"
  echo "       unresolved money and undelivered messages do not migrate — drain first"
  exit 1
fi
echo "  1. quiesce check: 0 pending bookings, 0 active holds, 0 undelivered webhooks"

# --- 1.5 closure audit: no reference may cross the tenant boundary ----------
# The schema permits a section to price off ANOTHER event's tier; extraction
# does not (that tier will not exist on the tenant plane). Remediation: remap
# legacy references onto per-event tiers that preserve the price. Money history
# is untouched — amounts were denormalized onto bookings at claim time (the S0
# integer-minor-units decision, paying off six stations later).
EVQ="select id from events where organizer_id=$ORG"
FOREIGN=$("${SHARED[@]}" -c "select count(*) from sections s
  join pricing_tiers pt on pt.id = s.pricing_tier_id
  where s.event_id in ($EVQ) and pt.event_id not in ($EVQ)")
if [ "$FOREIGN" != 0 ]; then
  "${SHARED[@]}" <<SQL >/dev/null
begin;
insert into pricing_tiers (event_id, name, price_minor_units)
select distinct s.event_id, 'LEGACY remap @' || pt.price_minor_units, pt.price_minor_units
from sections s join pricing_tiers pt on pt.id = s.pricing_tier_id
where s.event_id in ($EVQ) and pt.event_id not in ($EVQ);
update sections s set pricing_tier_id = r.id
from pricing_tiers pt, pricing_tiers r
where pt.id = s.pricing_tier_id and s.event_id in ($EVQ) and pt.event_id not in ($EVQ)
  and r.event_id = s.event_id and r.name = 'LEGACY remap @' || pt.price_minor_units;
update seats st set pricing_tier_id = r.id
from pricing_tiers pt, pricing_tiers r
where pt.id = st.pricing_tier_id and st.event_id in ($EVQ) and pt.event_id not in ($EVQ)
  and r.event_id = st.event_id and r.name = 'LEGACY remap @' || pt.price_minor_units;
commit;
SQL
  echo "  1.5 closure audit: $FOREIGN cross-tenant tier reference(s) found and remapped"
else
  echo "  1.5 closure audit: clean (no cross-tenant references)"
fi

# --- 2. schema: the same DDL, from the shared plane itself -------------------
"${TENANT[@]}" -c "drop schema public cascade; create schema public" >/dev/null 2>&1
docker compose exec -T postgres pg_dump -U ticketing --schema-only ticketing \
  | docker compose exec -T postgres-tenant-a psql -U ticketing -d ticketing -q
# flyway's ledger travels with the schema it describes — boot-time migrations
# on the tenant DB must see the same history or they would re-run into walls
docker compose exec -T postgres psql -U ticketing -d ticketing -c \
  "\copy (select * from flyway_schema_history order by installed_rank) to stdout" \
  | docker compose exec -T postgres-tenant-a psql -U ticketing -d ticketing -c \
  "\copy flyway_schema_history from stdin"
echo "  2. schema + migration ledger installed"

# --- 3. cross-plane FKs become soft BEFORE data lands ------------------------
# every FK pointing at customers (identity stays on the control plane)
"${TENANT[@]}" -c "select 'alter table ' || conrelid::regclass || ' drop constraint ' || conname || ';'
  from pg_constraint where confrelid = 'customers'::regclass" \
  | "${TENANT[@]}" >/dev/null
echo "  3. cross-plane FKs dropped (customer references are soft from here on)"

# --- 4. the copy: tenant-scoped rows, FK order ------------------------------
copy() { # $1 table, $2 scoped select
  docker compose exec -T postgres psql -U ticketing -d ticketing -c "\copy ($2) to stdout" \
    | docker compose exec -T postgres-tenant-a psql -U ticketing -d ticketing -c "\copy $1 from stdin"
}
EV="select id from events where organizer_id=$ORG"
BK="select id from bookings where event_id in ($EV)"
HD="select id from holds where event_id in ($EV)"
VN="select distinct venue_id from events where organizer_id=$ORG"
VS="select id from venue_sections where venue_id in ($VN)"
VR="select id from venue_rows where venue_section_id in ($VS)"

copy organizers        "select * from organizers where id=$ORG" >/dev/null
copy venues            "select * from venues where id in ($VN)" >/dev/null
copy venue_sections    "select * from venue_sections where id in ($VS)" >/dev/null
copy venue_rows        "select * from venue_rows where id in ($VR)" >/dev/null
copy venue_seats       "select * from venue_seats where venue_row_id in ($VR)" >/dev/null
copy events            "select * from events where organizer_id=$ORG" >/dev/null
copy pricing_tiers     "select * from pricing_tiers where event_id in ($EV)" >/dev/null
copy sections          "select * from sections where event_id in ($EV)" >/dev/null
copy seats             "select * from seats where event_id in ($EV)" >/dev/null
copy bookings          "select * from bookings where event_id in ($EV)" >/dev/null
copy booking_seats     "select * from booking_seats where booking_id in ($BK)" >/dev/null
copy standing_tickets  "select * from standing_tickets where booking_id in ($BK)" >/dev/null
copy payments          "select * from payments where booking_id in ($BK)" >/dev/null
copy holds             "select * from holds where event_id in ($EV)" >/dev/null
copy hold_seats        "select * from hold_seats where hold_id in ($HD)" >/dev/null
copy hold_standing     "select * from hold_standing where hold_id in ($HD)" >/dev/null
copy idempotency_keys  "select * from idempotency_keys where booking_id in ($BK)" >/dev/null
# the tenant's webhook plumbing: its partner row + destinations, so bookings
# made on the tenant plane still announce themselves (auth stays shared)
copy partners          "select * from partners where organizer_id=$ORG" >/dev/null
copy partner_webhooks  "select * from partner_webhooks where partner_id in (select id from partners where organizer_id=$ORG)" >/dev/null
echo "  4. data copied (venue geometry DUPLICATED — S1's proud sharing is S11's extraction cost)"

# --- 5. sequences: offset far past the shared plane (id collisions are forever) ---
for SEQ in $("${TENANT[@]}" -c "select sequencename from pg_sequences where schemaname='public'"); do
  LAST=$("${SHARED[@]}" -c "select last_value from $SEQ")
  "${TENANT[@]}" -c "select setval('$SEQ', $LAST + 10000000)" >/dev/null
done
echo "  5. sequences offset +10,000,000 (new tenant-side ids can never collide with shared ids)"

# --- 6. checksums: prove the copy before routing anything at it --------------
FAIL=0
for t in events seats bookings payments holds; do
  case $t in
    events) SCOPE="organizer_id=$ORG";;
    seats|holds) SCOPE="event_id in ($EV)";;
    bookings) SCOPE="event_id in ($EV)";;
    payments) SCOPE="booking_id in ($BK)";;
  esac
  SRC=$("${SHARED[@]}" -c "select count(*) || '/' || coalesce(md5(string_agg(id::text, ',' order by id)),'-') from $t where $SCOPE")
  DST=$("${TENANT[@]}" -c "select count(*) || '/' || coalesce(md5(string_agg(id::text, ',' order by id)),'-') from $t")
  if [ "$SRC" = "$DST" ]; then MARK=MATCH; else MARK=MISMATCH; FAIL=1; fi
  printf '     %-9s %s  [%s]\n' "$t" "$SRC" "$MARK"
done
[ "$FAIL" = 0 ] || { echo "ABORT: checksum mismatch — nothing was routed"; exit 1; }
echo "  6. checksums verified"

# --- 7. the cutover: one config line + a restart -----------------------------
grep -q "^tenant.route.$ORG=" "$CONF" || \
  printf 'tenant.route.%s=jdbc:postgresql://postgres-tenant-a:5432/ticketing\n' "$ORG" >> "$CONF"
restart_apps
# the shared-plane copies of A's cache entries describe the pre-cutover world
for id in $("${SHARED[@]}" -c "select id from events where organizer_id=$ORG"); do
  docker compose exec -T redis redis-cli del "avail:$id" "event:$id" >/dev/null 2>&1 || true
done
echo "  7. routed: tenant.route.$ORG -> postgres-tenant-a; apps restarted; cache purged"
echo
echo "MEGACORP extracted. Shared-plane copies of its rows remain (the directory"
echo "needs the event metadata; the rest awaits decommission) but the router makes"
echo "them unreachable for writes. Rollback is safe ONLY until the first tenant-side write."
