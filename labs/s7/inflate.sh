#!/usr/bin/env bash
# Volume for the migration labs: 1M synthetic customers. The seeded catalog's 201
# customers migrate in microseconds — real tables don't, and every locking lesson
# in S7 needs the table to be heavy enough to feel.
#
#   ./labs/s7/inflate.sh [rows]
set -euo pipefail
cd "$(dirname "$0")/../.."

ROWS=${1:-1000000}
PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

echo "inflating customers by $ROWS synthetic rows (no logins — pure table mass)..."
"${PSQL[@]}" -c "
insert into customers (email, full_name, password_hash)
select 'synthetic' || n || '@example.invalid',
       'Synthetic Customer ' || n,
       'not-a-real-hash'
from generate_series(1, $ROWS) n;" >/dev/null
echo "customers now: $("${PSQL[@]}" -c 'select count(*) from customers')"
echo "table size:    $("${PSQL[@]}" -c "select pg_size_pretty(pg_total_relation_size('customers'))")"
