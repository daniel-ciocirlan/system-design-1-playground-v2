#!/usr/bin/env bash
# The archaeology check (S12). Every station tag must still be a working
# system: check out each tag in a throwaway git worktree and run its full
# Testcontainers suite. The course's final claim — "you can rewind to any
# chapter and it runs" — is a thing we verify, not assert.
#
#   ./labs/close/check_tags.sh              # every s* tag, oldest first (slow!)
#   ./labs/close/check_tags.sh s0 s6 s12    # a spot-check sample
#
# Each tag's tests run against real Postgres/Redis via Testcontainers, so the
# compose stack's state is irrelevant — but Docker must be up, and the first
# old-tag run may download that tag's pinned Gradle distribution.
set -uo pipefail
cd "$(dirname "$0")/../.."

TAGS=("$@")
[ ${#TAGS[@]} -eq 0 ] && mapfile -t TAGS < <(git tag -l 's*' | sort -V)

# why: this host's docker daemon negotiates an API version Testcontainers
# mishandles; the pin lives in the CURRENT gradle test task, but older tags
# may predate it — the env var covers every era.
export DOCKER_API_VERSION=1.44

pass=0; fail=0
for tag in "${TAGS[@]}"; do
  wt="/tmp/tagcheck-$tag-$$"
  if ! git worktree add --detach "$wt" "$tag" >/dev/null 2>&1; then
    printf "%-4s ERROR (no such tag?)\n" "$tag"; fail=$((fail+1)); continue
  fi
  start=$(date +%s)
  if (cd "$wt" && ./gradlew -q test) > "$wt.log" 2>&1; then
    printf "%-4s PASS  (%ss)\n" "$tag" "$(( $(date +%s) - start ))"
    rm -f "$wt.log"; pass=$((pass+1))
  else
    printf "%-4s FAIL  (%ss) — log: %s.log\n" "$tag" "$(( $(date +%s) - start ))" "$wt"
    fail=$((fail+1))
  fi
  git worktree remove --force "$wt" >/dev/null 2>&1
done

echo
echo "tags: $((pass+fail))  pass: $pass  fail: $fail"
[ "$fail" -eq 0 ]
