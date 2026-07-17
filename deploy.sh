#!/usr/bin/env bash
# The rolling deploy: build once, then replace ONE replica at a time — recreate,
# wait until ITS OWN /ready passes, teach nginx the new address, then do the twin.
# The S0 graceful shutdown is the load-bearing part: the stopping replica flips
# to 503 (nginx retries those on the twin), drains its in-flight requests, and
# only then exits. Zero dropped requests is a property of this whole chain, not
# of any single piece.
#
#   ./deploy.sh            # deploy the current working tree (rebuild + replace)
#   ./deploy.sh --restart  # same-image rolling restart (no rebuild)
set -euo pipefail
cd "$(dirname "$0")"

FORCE=""
if [[ "${1:-}" == "--restart" ]]; then
  FORCE="--force-recreate"
else
  echo "== building the new version"
  docker compose build app-blue app-green
fi

for color in blue green; do
  echo "== replacing app-$color"
  docker compose up -d --no-deps $FORCE "app-$color"
  echo -n "   waiting for app-$color /ready "
  until docker compose exec -T "app-$color" curl -fsS http://localhost:8080/ready >/dev/null 2>&1; do
    echo -n "."; sleep 1
  done
  echo " ok"
  # the recreated container has a new IP; a reload makes nginx re-resolve it
  docker compose exec -T nginx nginx -s reload
  sleep 2   # let the passive-fail window clear before touching the twin
done
echo "== deploy complete: both replicas on the new version, nginx routing to both"
