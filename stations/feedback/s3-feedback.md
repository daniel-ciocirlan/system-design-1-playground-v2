# S3 feedback (live dry-run, closed 2026-07-29)

## Verdict (Daniel)

Landed okay. Too much API *mechanics* relative to *system design* — mechanics
mostly worked (scripts that could fail were helpful when they did) but
dragged. Clarified at S4: this does NOT mean cutting mechanics — students
must see the work; the fix is pacing/framing (design first, diagrams, then
the mechanics carry weight instead of drag).

## Three focus shifts (incorporate into recording)

1. **Place in the story, explicit:** all current "clients" are internal —
   breaking them is free, and that is the ONLY reason commit A is legal as a
   hard cutover. Contrast with the external-clients protocol: notice → serve
   both roads → watch old-road traffic decrease → deadline → change. (Born
   from Daniel's live objection "didn't we just error clients under their
   feet?" — script the question and the timing answer.)
2. **Pagination as API design**, taught in docs/diagrams (addressing models:
   position vs value; what cursors do and DON'T promise), not primarily in
   code.
3. **Orientation ritual** at station open: where we are in the app's design,
   why this station now, what it enables later.

## Content fixes

- Add the "cursor is NOT a snapshot" honesty beat — s3.md §5.1 currently
  overclaims ("inserts and deletes cannot shift it"). Precise promise: every
  row stable for the whole walk returns exactly once; the anomaly set shrinks
  to rows that actually changed. Dry-run proof: cursor walk returned 57 rows
  (50 seeded + 7 transient DRIFT), still exact-once on the audit set.
- **ErrorCode enum upgrade (Daniel's design):** replace string code literals
  with a closed enum → the compiler enforces the emission set; the catalog
  test collapses to EnumSet-vs-doc-table diff (no regexes to rot). Teach as
  the endgame of the textual test — "unrepresentable beats checked" applied
  to the error surface.
- Anticipate both UNVERSIONED_PATH objections: (a) "shouldn't unknown paths
  be plain NOT_FOUND?" — they are; the pointer is scoped to old API prefixes
  only; (b) the timing objection above.

## Defects found live

- **Systemic: squashed tags.** s2..s3 is ONE commit (misnamed "engagement
  tracking"); the four-commit story in s3.md exists nowhere. Consequence: the
  expand state (both pagination roads open) was never committed, so the drift
  duel is IMPOSSIBLE at any committed state. Dry-run workaround — student
  re-opens the offset road on a throwaway branch (repo method + service
  method + controller branch) — turned out to be a BETTER exercise (expand
  phase practiced in reverse); recommend keeping it as the official path.
  Decide repo-wide: re-author tags as real commit sequences, or reword all
  station docs to "one tag per station; the story lives in the walkthrough."
- `labs/s3/walk.sh` dies silently when a page request fails — it must PRINT
  the error body (commit C's 400 pointer is the whole demo).
- `partner-sim` requires Node ≥ 18 (global fetch, modern syntax) —
  undocumented; on old Node it dies with a bare SyntaxError. Add to chapter
  notes + a first-line guard: `if (!globalThis.fetch) { console.error(
  'partner-sim needs Node 18+'); process.exit(2); }`. (Daniel's node was a
  pnpm-shimmed v10.14 shadowing nvm.)
- Labs extraction: students on earlier states need per-station `git show
  s3:labs/s3/<f> >` commands in the notes (recurring since S1).
- Testcontainers 2.0.5 fix must be cherry-picked onto every station branch —
  recurring friction until tags are re-authored with the fix baked in.

## AI-agent advisory (Daniel's directive — add to chapter notes)

Tell students to hand tedious environment failures to their AI coding agent
to diagnose: Testcontainers/Docker API drift, Node version shims (pnpm/nvm
PATH shadowing), stale Gradle daemons. The dry-run hit all of these; each
cost minutes and taught nothing about system design. These are exactly the
problem class agents diagnose well (error message + `which`/`type`/versions).

## The gauntlet — what it is and how it works (note for course docs)

`labs/gauntlet/gauntlet.sh` is the cumulative regression arsenal. Every
station's BREAK is weaponized: the exact attack that once drew blood is
replayed against the current system, and each weapon renders its verdict
from data — HTTP status distributions plus SQL anomaly queries — exiting
nonzero on any failure. The arsenal only grows: S2 armed last-seat crowd,
standing stampede, anomaly sweep; S3 added catalog churn, offset ghost,
strict consumer (partner-sim). It runs at every station close, forever. The
promise: nothing the course fixes can silently unfix. (Historical proof: at
S12 the randomly-targeting S3 strict-consumer weapon caught a real latent S8
pricing bug.)

## Dry-run calibration numbers

Drift duel (offset): 1 skip + 2 dups / 2 dups / (3rd not run); cursor:
exact-once every run. Partner-sim: 7,452 shape checks OK; after rename —
SHAPE VIOLATION at page[0].items[0].venueName, exit 1. Gauntlet: 6/6 green.
