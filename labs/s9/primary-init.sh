#!/bin/bash
# Runs ONCE, at first boot of a FRESH primary volume (docker-entrypoint-initdb.d).
# Creates the role the replica connects as and opens pg_hba for replication.
# An existing data volume never re-runs this: bringing replication to an old
# stack needs `docker compose down -v` first (then re-seed).
set -euo pipefail

psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<-'SQL'
	create role replicator with replication login password 'replicator';
SQL

# why: replication connections only match records that say "replication" in the
# database column — the catch-all "host all all all" line the image writes does
# NOT cover them, so the walreceiver would be refused without this.
echo "host replication replicator all scram-sha-256" >> "$PGDATA/pg_hba.conf"
