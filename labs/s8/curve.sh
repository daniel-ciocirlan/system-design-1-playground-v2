#!/usr/bin/env bash
# The scaling curve: the same spike against 4, 2, 1 replicas — fresh drop event
# per rung so every crowd fights over identical inventory. Reads out throughput,
# p99s, and the outcome mix; the lesson is in where the numbers STOP improving.
#
# why the rungs run DESCENDING (4 -> 2 -> 1): nginx resolves upstream names once,
# at config load, and a STOPPED container disappears from Docker's DNS — so an
# nginx (re)start with backends down refuses to boot ("host not found in
# upstream"; we found out the hard way). Only ever stopping replicas keeps every
# resolved IP valid and nginx untouched for the whole measurement. The stopped
# ones just go passively down (max_fails) — which is exactly how a real LB sees
# a real dead backend.
#
# Host honesty: this whole fleet shares one machine's cores with postgres and k6
# itself — the curve's SHAPE is real (what spreads, what serializes), the
# absolute ceiling is partly the lab host's. Say both on camera.
#
#   docker compose -f docker-compose.yml -f labs/s8/compose.scale.yml up -d
#   ./labs/s8/curve.sh [spike-rps] [duration]
set -euo pipefail
cd "$(dirname "$0")/../.."

RPS=${1:-150}
DUR=${2:-60s}
COMPOSE=(docker compose -f docker-compose.yml -f labs/s8/compose.scale.yml)
ALL=(app-blue app-green app-3 app-4)

# preflight: nginx-scale.conf names all EIGHT replicas and nginx refuses to boot
# while any name is unresolvable — so the whole fleet comes up first, nginx boots
# while every name resolves, and only then do we start stopping things.
echo "== preflight: full fleet up, then the front door"
"${COMPOSE[@]}" start app-blue app-green app-3 app-4 app-5 app-6 app-7 app-8 >/dev/null 2>&1 || \
  "${COMPOSE[@]}" up -d app-blue app-green app-3 app-4 app-5 app-6 app-7 app-8 >/dev/null 2>&1
for r in "${ALL[@]}"; do
  until "${COMPOSE[@]}" exec -T "$r" curl -fsS http://localhost:8080/ready >/dev/null 2>&1; do sleep 1; done
done
"${COMPOSE[@]}" up -d --force-recreate nginx >/dev/null 2>&1
until curl -sf localhost:8080/ready >/dev/null 2>&1; do sleep 1; done

rung() { # $1 = replica count, $2... = replicas that stay up (stop the rest; never start)
  local n=$1; shift
  local up=("$@")
  echo "== rung: $n replica(s) — ${up[*]}"
  for r in "${ALL[@]}"; do
    [[ " ${up[*]} " == *" $r "* ]] || "${COMPOSE[@]}" stop "$r" >/dev/null 2>&1 || true
  done
  for r in "${up[@]}"; do
    until "${COMPOSE[@]}" exec -T "$r" curl -fsS http://localhost:8080/ready >/dev/null 2>&1; do sleep 1; done
  done

  # warmup: force nginx to DISCOVER the stopped replicas now (each discovery can
  # cost a 2s connect timeout) so they're marked down (fail_timeout=300s) before
  # the measurement starts — the crowd should measure the system, not the corpses
  for i in $(seq 1 25); do curl -s -o /dev/null --max-time 15 localhost:8080/v1/events?limit=1 || true; done

  ./labs/s8/drop_event.sh
  K6_SCRIPT=onsale.js K6_DURATION=$DUR SPIKE_RPS=$RPS \
    "${COMPOSE[@]}" --profile load run --rm k6 2>&1 \
    | grep -E "spike_booked|spike_conflict|spike_sold_out|http_reqs|spike_availability|spike_booking|http_req_failed" \
    | grep -vE "running|✓ (availability|booking)" | sed "s/^/   [$n] /"
  echo
}

# also stop the unused upper fleet so rung 4 is honestly 4
for r in app-5 app-6 app-7 app-8; do "${COMPOSE[@]}" stop "$r" >/dev/null 2>&1 || true; done

rung 4 app-blue app-green app-3 app-4
rung 2 app-blue app-green
rung 1 app-blue

echo "restoring the pair + front door..."
"${COMPOSE[@]}" start app-blue app-green >/dev/null 2>&1
# why the BASE compose file here: nginx-scale.conf names all eight replicas and
# most are now stopped — recreating nginx on the base config (blue+green only)
# is the one combination whose names all resolve
docker compose up -d --force-recreate nginx >/dev/null 2>&1
until curl -sf localhost:8080/ready >/dev/null 2>&1; do sleep 1; done
echo "curve complete — fleet back to app-blue + app-green behind the base config"
