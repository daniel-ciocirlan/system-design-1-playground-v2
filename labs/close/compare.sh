#!/usr/bin/env bash
# The closing ritual (S12). Runs the UNTOUCHED k6/baseline.js — unchanged since
# S0, the course's golden profile — against the final stack, and prints it
# side-by-side with the official S0 numbers recorded in stations/s0.md.
#
#   ./labs/close/compare.sh            # full 2m run, like S0's
#   K6_DURATION=60s ./labs/close/compare.sh
#
# The S0 column is parsed from s0.md itself, not hardcoded here: the ritual is
# the course keeping the promise it made in its first chapter. Twelve stations
# of machinery later, every number that moved gets a sentence of explanation
# (stations/s12.md) — including the ones that moved the wrong way.
set -euo pipefail
cd "$(dirname "$0")/../.."

RUN_OUT=$(mktemp /tmp/close_run.XXXXXX)
trap 'rm -f "$RUN_OUT"' EXIT

echo "== the final baseline (k6/baseline.js, byte-identical to S0's) =="
docker compose --profile load run --rm k6 2>&1 | tee "$RUN_OUT" | tail -4
echo

# --- S0 column: the table under "Recorded S0 baseline" in stations/s0.md -----
# rows look like: | `create_booking` | 111ms | 116ms | 119ms |
s0_row() {
  awk -v path="$1" '
    /^## Recorded S0 baseline/ {in_s=1}
    in_s && index($0, "`" path "`") {
      split($0, c, "|")
      for (i = 3; i <= 5; i++) gsub(/ /, "", c[i])
      print c[3], c[4], c[5]; exit
    }' stations/s0.md
}

# --- final column: the per-path trend line from the k6 summary ---------------
# lines look like: ✓ { name:create_booking }......: avg=... med=111ms p(95)=...
to_ms() { # 999.29µs / 15.7ms / 1.2s -> ms
  awk -v v="$1" 'BEGIN {
    if (v ~ /µs$/)      printf "%.1fms", substr(v,1,length(v)-3)/1000
    else if (v ~ /ms$/) print v
    else if (v ~ /s$/)  printf "%.0fms", substr(v,1,length(v)-1)*1000
    else print v "ms" }'
}
now_row() {
  local line med p95 p99
  line=$(awk -v tag="{ name:$1 }" 'index($0,tag) && index($0,"med=")' "$RUN_OUT")
  med=$(awk '{for(i=1;i<=NF;i++) if($i ~ /^med=/)   print substr($i,5)}' <<<"$line")
  p95=$(awk '{for(i=1;i<=NF;i++) if($i ~ /^p\(95\)=/) print substr($i,7)}' <<<"$line")
  p99=$(awk '{for(i=1;i<=NF;i++) if($i ~ /^p\(99\)=/) print substr($i,7)}' <<<"$line")
  echo "$(to_ms "$med") $(to_ms "$p95") $(to_ms "$p99")"
}

echo "== S0 (stations/s0.md) vs the final system, same profile =="
printf "%-16s | %-22s | %-22s | %s\n" "path" "S0  p50/p95/p99" "now p50/p95/p99" "p95"
printf -- "-----------------+------------------------+------------------------+------\n"
for path in list_events event_detail availability login create_booking; do
  read -r s50 s95 s99 <<<"$(s0_row "$path")"
  read -r n50 n95 n99 <<<"$(now_row "$path")"
  ratio=$(awk -v a="${n95%ms}" -v b="${s95%ms}" 'BEGIN {printf "x%.2f", a/b}')
  printf "%-16s | %-22s | %-22s | %s\n" \
    "$path" "$s50 / $s95 / $s99" "$n50 / $n95 / $n99" "$ratio"
done
echo

failed=$(awk 'index($0,"http_req_failed") {for(i=1;i<=NF;i++) if($i ~ /%$/) {print $i; exit}}' "$RUN_OUT")
created=$(awk 'index($0,"booking_created") {print $2; exit}' "$RUN_OUT")
echo "http_req_failed: ${failed:-?}   bookings created: ${created:-?}   (S0: 0 failures, 601 created in 2m)"
echo
echo "What the S0 profile can NOT see (the point of the ritual): every number"
echo "above survived S2 constraints, S4 idempotency, S5 holds+outbox+sweeper,"
echo "S7 zero-downtime deploys, S8 two stateless replicas, S9 replica+RYW,"
echo "S10 cache, S11 tenant attribution+budgets. Regressions are explained,"
echo "line by line, in stations/s12.md — honesty is part of the ritual."
