#!/usr/bin/env bash
# THE GAUNTLET — every attack that ever broke this system, replayed against the
# current build. Each station adds a weapon when it fixes something; the whole set
# must stay green forever. A future station that quietly re-breaks an old
# guarantee gets caught here, in public.
#
#   ./labs/gauntlet/gauntlet.sh          # needs the compose stack up + seeded
#   STATION=4 ./labs/gauntlet/gauntlet.sh   # only the weapons that exist by S4
#   WEAPON=retry ./labs/gauntlet/gauntlet.sh   # only matching weapon files
#
# This file is the RUNNER. The weapons themselves live one-per-file in
# labs/gauntlet/weapons/ and each one is independently runnable:
#
#   ./labs/gauntlet/weapons/s4-retry-storm.sh
#
# The runner logs in once, exports the token, then executes each weapon as its
# OWN PROCESS and reads the single `VERDICT ...` line it prints on stdout. A
# weapon that dies — syntax error, unbound variable, a stray `exit` — costs one
# FAIL line, not the whole run. (That shape is the point: a regression arsenal
# that crashes tells you nothing.)
set -uo pipefail
cd "$(dirname "$0")/../.."
source labs/gauntlet/common.sh

STATION=${STATION:-}      # run only weapons from stations <= N
STATION=${STATION#[Ss]}   # STATION=S4 and STATION=4 both work
WEAPON=${WEAPON:-}        # run only weapon files whose name contains this

# ---- weapon selection -------------------------------------------------------
# Sorted by station NUMBER, not by filename: lexically "s10" sorts before "s2",
# which would replay the course backwards. Each path is tagged with its leading
# station number, sorted `-k1,1n` on that tag (filename as the tiebreak, so the
# order is stable), and the tag is then cut back off.
# (NWEAPONS is counted by hand: bash 3.2 — still the default on macOS — treats an
# empty array as unset under `set -u`, so ${#WEAPONS[@]} would abort the runner
# on a no-match instead of reporting it.)
WEAPONS=(); NWEAPONS=0
while IFS= read -r w; do
  [[ -n "$w" ]] && { WEAPONS+=("$w"); NWEAPONS=$((NWEAPONS + 1)); }
done < <(
  for f in labs/gauntlet/weapons/s*.sh; do
    [[ -f "$f" ]] || continue
    b=${f##*/}
    n=${b#s}; n=${n%%-*}
    [[ "$n" =~ ^[0-9]+$ ]] || continue
    [[ -n "$STATION" && "$n" -gt "$STATION" ]] && continue
    [[ -n "$WEAPON" && "$b" != *"$WEAPON"* ]] && continue
    printf '%s\t%s\n' "$n" "$f"
  done | sort -t$'\t' -k1,1n -k2,2 | cut -f2-
)

if [[ "$NWEAPONS" -eq 0 ]]; then
  echo "no weapons matched (STATION='${STATION}' WEAPON='${WEAPON}')" >&2
  exit 2
fi

if [[ -n "$STATION" || -n "$WEAPON" ]]; then
  SCOPE=""
  [[ -n "$STATION" ]] && SCOPE="stations S0-S$STATION"
  [[ -n "$WEAPON" ]] && SCOPE="${SCOPE:+$SCOPE, }matching '$WEAPON'"
  NOUN=weapons; [[ "$NWEAPONS" -eq 1 ]] && NOUN=weapon
  echo "THE GAUNTLET — $NWEAPONS $NOUN ($SCOPE)"
else
  echo "THE GAUNTLET — replaying every attack this system has survived"
fi
echo

# ---- preflight, once --------------------------------------------------------
require_tools                              # exports GAUNTLET_PREFLIGHT_DONE
GAUNTLET_TOKEN=$(customer_token)           # one login for the whole run...
export GAUNTLET_TOKEN                      # ...reused by every child weapon

# ---- the run ----------------------------------------------------------------
PASS=0; FAIL=0
RESULTS=()

for w in "${WEAPONS[@]}"; do
  SLUG=${w##*/}; SLUG=${SLUG%.sh}
  # stdout is captured (that's where the verdict is); stderr is left alone so
  # each weapon's progress narration still streams live to the terminal.
  OUT=$("$w"); RC=$?
  LINE=$(grep '^VERDICT ' <<<"$OUT" | tail -1)
  if [[ -z "$LINE" ]]; then
    LAST=$(grep -v '^[[:space:]]*$' <<<"$OUT" | tail -1)
    [[ -n "$LAST" ]] || LAST="(no stdout — see the messages above)"
    FAIL=$((FAIL + 1)); RESULTS+=("  FAIL  $SLUG — weapon crashed (exit $RC): $LAST")
  else
    REST=${LINE#VERDICT }
    STATE=${REST%% *}; REST=${REST#* }
    NAME=${REST%% :: *}; EVIDENCE=${REST#* :: }
    if [[ "$STATE" == PASS ]]; then
      PASS=$((PASS + 1)); RESULTS+=("  PASS  $NAME — $EVIDENCE")
    else
      FAIL=$((FAIL + 1)); RESULTS+=("  FAIL  $NAME — $EVIDENCE")
    fi
  fi
done

# ---- verdict ----------------------------------------------------------------
echo
echo "=============================================================="
for line in ${RESULTS[@]+"${RESULTS[@]}"}; do echo "$line"; done
echo "=============================================================="
TOTAL=$((PASS + FAIL))
if [[ "$FAIL" == 0 ]]; then
  echo "GAUNTLET SURVIVED: $PASS/$TOTAL — every attack that ever broke this system now bounces off"
else
  echo "GAUNTLET FAILED: $FAIL of $TOTAL weapons drew blood — a fixed break has reopened"
  exit 1
fi
