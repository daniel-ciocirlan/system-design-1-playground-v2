#!/usr/bin/env bash
# The distance knob. Puts a simulated ocean between the app and its PRIMARY
# database — the write path and nothing else. Reads are untouched on purpose:
# the replica and the cache stay "local", which is precisely the multi-region
# read-replica shape (reads follow the user, writes go home to one region).
#
#   ./labs/s12/wan.sh 150     # 150ms of round-trip distance to the primary
#   ./labs/s12/wan.sh 0       # proxy stays in the path, zero added distance
#   ./labs/s12/wan.sh off     # take the proxy out; direct db.url restored
#   ./labs/s12/wan.sh status  # where does the write path go right now?
#
# Like S11's extraction, this is an OPERATION, not a code state: the script
# rewrites db.url in config/docker.properties (toxiproxy <-> postgres) and
# restarts the app replicas; the rung itself (0/50/150/300) is just a toxic on
# the proxy and switches with no restart. The delay is applied once per query
# round trip — which is the entire lesson: a chatty transaction pays it once
# per STATEMENT, not once per request.
set -euo pipefail
cd "$(dirname "$0")/../.."

CONF=config/docker.properties
DIRECT='db.url=jdbc:postgresql://postgres:5432/ticketing'
PROXIED='db.url=jdbc:postgresql://toxiproxy:5432/ticketing'

usage() { echo "usage: wan.sh <rtt-ms | off | status>"; exit 1; }
[ $# -eq 1 ] || usage
MODE="$1"

# why python not sed -i: the file is bind-mounted INTO the app containers;
# sed -i replaces the inode and the mount keeps serving the old file.
swap_url() {
  python3 - "$1" "$2" <<'EOF'
import sys
src, dst = sys.argv[1], sys.argv[2]
p = "config/docker.properties"
s = open(p).read()
if dst in s:
    print(f"db.url already points at {dst.split('//')[1].split(':')[0]}")
    sys.exit(0)
assert src in s, f"expected line not found in {p}: {src}"
with open(p, "w") as f:
    f.write(s.replace(src, dst))
print(f"db.url -> {dst.split('//')[1].split(':')[0]}")
EOF
}

restart_apps() {
  echo "restarting app replicas to pick up the new db.url..."
  docker compose restart app-blue app-green >/dev/null
  for svc in app-blue app-green; do
    until [ "$(docker inspect -f '{{.State.Health.Status}}' \
        "$(docker compose ps -q $svc)")" = "healthy" ]; do sleep 1; done
  done
  echo "both replicas healthy"
}

cli() { docker compose exec -T toxiproxy /toxiproxy-cli "$@"; }

case "$MODE" in
  status)
    echo -n "write path: "
    if grep -qF "$PROXIED" "$CONF"; then echo "app -> toxiproxy -> postgres"; else echo "app -> postgres (direct)"; fi
    cli inspect postgres-wan 2>/dev/null || echo "(toxiproxy not running)"
    ;;

  off)
    if docker compose ps -q toxiproxy 2>/dev/null | grep -q .; then
      cli toxic remove -n wan postgres-wan 2>/dev/null || true
    fi
    swap_url "$PROXIED" "$DIRECT"
    restart_apps
    docker compose --profile wan stop toxiproxy >/dev/null 2>&1 || true
    echo "the ocean is gone: writes are direct again"
    ;;

  ''|*[!0-9]*)
    usage
    ;;

  *)
    docker compose --profile wan up -d --wait toxiproxy >/dev/null
    if ! grep -qF "$PROXIED" "$CONF"; then
      swap_url "$DIRECT" "$PROXIED"
      restart_apps
    fi
    cli toxic remove -n wan postgres-wan >/dev/null 2>&1 || true
    if [ "$MODE" -gt 0 ]; then
      # one latency toxic carrying the full RTT figure: each request toward
      # postgres is held for MODE ms; responses flow back undelayed
      cli toxic add -t latency -n wan -a latency="$MODE" postgres-wan >/dev/null
    fi
    echo "distance to the primary: ${MODE}ms round-trip (per query round trip)"
    ;;
esac
