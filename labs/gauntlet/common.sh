#!/usr/bin/env bash
# Shared ground for every gauntlet weapon.
#
# Sourced (never executed) by labs/gauntlet/weapons/*.sh and by the runner. It
# owns the things more than one weapon needs: where the app lives, how to reach
# the database, how to log in, and the one-line machine-readable verdict format
# the runner parses.
#
# Portability note: this file and every weapon must run on macOS's BSD userland
# as well as GNU/Linux. No `date +%s%N`, no `grep -P`, no `head -n -1`, no
# `shuf`, no `sed -i` without a suffix argument, no `readlink -f`.

BASE=${BASE_URL:-http://localhost:8080}
GATEWAY=${GATEWAY_URL:-http://localhost:9090}
SINK=${SINK_URL:-http://localhost:9091}
PSQL=(docker compose exec -T postgres psql -U ticketing -d ticketing -qtA)

# Seeded partner credentials — the gauntlet is coupled to ./gradlew seed here.
# ACTIVE partner (S4-S8 weapons) and the deliberately revoked one (S4 stranger).
PARTNER_TOKEN=${PARTNER_TOKEN:-tk_live_tickethub_c8f2a9d4e61b7305}
REVOKED_PARTNER_TOKEN=${REVOKED_PARTNER_TOKEN:-tk_live_retired_partner_00000000}

# ---- verdicts ---------------------------------------------------------------
# Every weapon ends with exactly one verdict() call and `exit ${_VERDICT_RC}`.
# The single stdout line is the weapon's whole contract with the runner:
#
#   VERDICT PASS S2 last-seat crowd :: seat 41: 1x201, 15x409, ...
#
# Everything else a weapon prints (progress, noise) goes to stderr, so it
# streams live to the terminal without polluting the parse.
_VERDICT_RC=0

verdict() { # $1 = weapon name, $2 = 0|1 (ok/fail), $3 = evidence
  local state=FAIL
  if [[ "$2" == 0 ]]; then state=PASS; _VERDICT_RC=0; else _VERDICT_RC=1; fi
  # flatten newlines: the verdict is ONE line, always
  printf 'VERDICT %s %s :: %s\n' "$state" "$1" "${3//$'\n'/ }"
}

log() { printf '%s\n' "$*" >&2; }   # progress -> stderr, never captured

# ---- preflight --------------------------------------------------------------
# The runner calls this once and exports GAUNTLET_PREFLIGHT_DONE; a weapon run
# on its own does the checks itself.
require_tools() {
  [[ -n "${GAUNTLET_PREFLIGHT_DONE:-}" ]] && return 0
  command -v jq >/dev/null || { log "jq required"; exit 2; }
  command -v node >/dev/null || { log "node 18+ required (partner-sim weapon)"; exit 2; }
  curl -sf "$BASE/ready" >/dev/null \
    || { log "app not ready at $BASE — docker compose up -d && ./gradlew seed"; exit 2; }
  export GAUNTLET_PREFLIGHT_DONE=1
}

# ---- lazy login -------------------------------------------------------------
# The runner logs in once and exports GAUNTLET_TOKEN; a weapon run on its own
# logs in for itself and caches the result. This is what makes every weapon
# independently runnable.
customer_token() {
  if [[ -n "${GAUNTLET_TOKEN:-}" ]]; then printf '%s' "$GAUNTLET_TOKEN"; return 0; fi
  if [[ -z "${_CUSTOMER_TOKEN:-}" ]]; then
    _CUSTOMER_TOKEN=$(curl -s -X POST "$BASE/v1/auth/login" -H 'Content-Type: application/json' \
      -d '{"email":"customer150@example.com","password":"demo"}' | jq -r '.token')
    [[ "$_CUSTOMER_TOKEN" != null && -n "$_CUSTOMER_TOKEN" ]] \
      || { log "login failed — is the catalog seeded?"; exit 2; }
  fi
  printf '%s' "$_CUSTOMER_TOKEN"
}

book() { # $1 = event id, $2 = json payload -> prints http status
  curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE/v1/events/$1/bookings" \
    -H "Authorization: Bearer $(customer_token)" -H 'Content-Type: application/json' -d "$2"
}

# ---- portable helpers -------------------------------------------------------
# A unique-enough suffix for idempotency keys and correlation ids. NOT
# `date +%s%N`: BSD date has no %N and emits a literal "N", which still yields a
# unique-looking string, so the weapon keeps passing while the code under it is
# wrong. Seconds + pid is unique per run and portable.
gkey_suffix() { printf '%s-%s' "$(date +%s)" "$$"; }

# Portable stand-in for GNU `shuf` (coreutils-only; absent on macOS).
shuffle_lines() { awk 'BEGIN{srand()} {printf "%.9f\t%s\n", rand(), $0}' | sort -n | cut -f2-; }
