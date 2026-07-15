#!/usr/bin/env bash
# Paginate the whole event catalog while churn.sh rewrites it, then audit the walk.
#
# The audit set is the SEEDED events (never touched by churn) — every one of them
# exists for the entire walk, so a correct pagination must return each EXACTLY once.
#
#   ./labs/s3/walk.sh offset     # pages by row position — drifts under churn
#   ./labs/s3/walk.sh cursor     # pages by keyset value — stable under churn
#
# EVENTS_URL overrides the endpoint (default http://localhost:8080/v1/events);
# on the s2 tag, where the API is unversioned: EVENTS_URL=http://localhost:8080/events
# PAGE (default 10) and PAUSE_MS between pages (default 150) stretch the walk out
# so churn has time to interleave — the drama needs a slow reader.
set -euo pipefail
cd "$(dirname "$0")/../.."

MODE=${1:?usage: walk.sh offset|cursor}
EVENTS_URL=${EVENTS_URL:-http://localhost:8080/v1/events}
PAGE=${PAGE:-10}
PAUSE_MS=${PAUSE_MS:-150}
PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

snapshot=$("${PSQL[@]}" -c "select id from events where name not like 'DRIFT-%' order by id")
echo "audit set: $(wc -w <<<"$snapshot") seeded events; walking with $MODE, page size $PAGE..."

seen_file=$(mktemp)
trap 'rm -f "$seen_file"' EXIT
pages=0

if [[ "$MODE" == "offset" ]]; then
  offset=0
  while true; do
    body=$(curl -sf "$EVENTS_URL?limit=$PAGE&offset=$offset")
    count=$(jq '.items | length' <<<"$body")
    jq -r '.items[].id' <<<"$body" >>"$seen_file"
    pages=$((pages + 1)); offset=$((offset + PAGE))
    [[ "$count" -lt "$PAGE" ]] && break
    sleep "$(awk "BEGIN{print ${PAUSE_MS}/1000}")"
  done
else
  cursor=""
  while true; do
    url="$EVENTS_URL?limit=$PAGE"
    [[ -n "$cursor" ]] && url="$url&cursor=$cursor"
    body=$(curl -sf "$url")
    jq -r '.items[].id' <<<"$body" >>"$seen_file"
    pages=$((pages + 1))
    cursor=$(jq -r '.nextCursor // empty' <<<"$body")
    [[ -z "$cursor" ]] && break
    sleep "$(awk "BEGIN{print ${PAUSE_MS}/1000}")"
  done
fi

echo "walked $pages pages, $(wc -l <"$seen_file") rows returned"

skipped=0; duplicated=0
for id in $snapshot; do
  n=$(grep -cx "$id" "$seen_file" || true)
  if [[ "$n" -eq 0 ]]; then skipped=$((skipped + 1)); echo "  SKIPPED   event $id — never returned"; fi
  if [[ "$n" -ge 2 ]]; then duplicated=$((duplicated + 1)); echo "  DUPLICATE event $id — returned $n times"; fi
done

echo
if [[ "$skipped" -eq 0 && "$duplicated" -eq 0 ]]; then
  echo "RESULT ($MODE): exact-once — every seeded event returned exactly one time"
else
  echo "RESULT ($MODE): $skipped skipped, $duplicated duplicated — the page moved under the reader"
fi
