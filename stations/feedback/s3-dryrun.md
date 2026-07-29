# S3 dry-run transcript — teacher walkthrough + Daniel's responses

Station: S3 — Consumers & Contracts. Student starts on his my-s2 branch
(≈ s2 state: races fixed, gauntlet armed, tests green).

---

## Exchange 1 — the requirement + predict-first

**Teacher:** The requirement in product words: a partner integrates — polls
the catalog, books on behalf of their users. Until today every consumer of
this API lived in this repo (storefront, k6, tests) and moved in the same
commit as the API. Now there are three consumers, and one is code we will
never see and cannot fix. Predict-first: **what's the first thing that goes
wrong?**

**Daniel:** predicted undocumented error statuses ("API returns a plain
status without an explanation") — a real S3 surface, but not the first
casualty.

## Exchanges 2–3 — the silent rename break

Daniel performed the rename (venueName → venue) on a throwaway branch:
compile green, deploy clean, storefront `undefined` (no console error), k6
100% green, curl shows the field gone. Answer to "when did anything tell
anyone?": never. Sentence minted: "the compiler protects callers inside the
process; nothing protects callers across the network — unless we build it."
Detour: Flyway checksum clash from his hand-written V3 vs tag V3 → taught
`down -v` purge + why checksum validation is a feature.

## Exchanges 4–6 — the three contested surfaces

Daniel: path versioning ✓ (property taught: the version must live somewhere
the consumer explicitly wrote down); pagination + errors "not sure" → taught
offset's addressing-by-position (bystander corruption) vs keyset, and the
catalog + enforcement. TWO PUSHBACKS, both productive:
- "Cursors still see different data under churn — what does the token fix?"
  → forced the honest scoping (not a snapshot; exact-once for stable rows).
  STATION FIX adopted.
- "Why not just an integration test?" → set-enumeration vs runtime-sampling
  argument; Daniel countered with doc-as-test-resource; converged on the
  ErrorCode-enum design (STATION UPGRADE, credited to Daniel). Teacher
  over-claimed agreement once; Daniel called it ("don't gaslight me") —
  format note: steelman student positions AS theirs.

## Exchanges 7–10 — commits A & B, written by the student

Commit A: ENDPOINT_VERSION constant; missed race.js/conflict.js (grep-don't-
recall taught); pushed back on UNVERSIONED_PATH (resolved: scoped to old API
prefixes, plain NOT_FOUND elsewhere; lives in the app.error(404) handler
with the HANDLED-attribute guard). Commit B: wrote listPage; given full
end-state for EventCursor / EventSlice / EventPage / controller / app.js.
LIVE BUG: 500 on first page — service `Long` vs repository `long` (null
unboxing NPE); taught trace-id → log diagnosis first; rejected his
"limit → old impl" dispatch fix (limit is page size for BOTH styles; no
cursor = first page).

## Exchange 11 — the drift duel

Discovered s2..s3 is ONE squashed commit ("engagement tracking") — expand
state never committed → Daniel rebuilt the offset road on a throwaway
branch (kept as official exercise). Duel results: offset 1 skip + 2 dups /
2 dups (dup-dominant, predicted ✓; skipped event 15 = untouched bystander);
cursor exact-once ×2 (57 rows incl. 7 transient DRIFT — proof of the
not-a-snapshot scoping).

## Exchanges 12–15 — commits C & D + the payoff

Commit C: offset rejected with pointer (walk.sh offset dies but SILENTLY —
lab defect). Commit D: docs/api.md + test suite pulled (needed Testcontainers
cherry-pick reminder); partner-sim blocked by Node 10 (pnpm shim shadowing
nvm — diagnosed via type/which; feedback: document Node ≥ 18 + version
guard). Payoff landed: same rename → SHAPE VIOLATION at
page[0].items[0].venueName, exit 1 (7,452 checks green before). Gauntlet 6/6.

## Exchange 16 — objection + close

Daniel's objection: "moving to /v1 errored the old paths — isn't that
breaking clients under their feet?" → the timing answer (all consumers were
first-party at commit A; last free breaking change) + external-clients
protocol. Verdict delivered → s3-feedback.md.

*Station closed 2026-07-29. S4 continues in s4-dryrun.md.*
