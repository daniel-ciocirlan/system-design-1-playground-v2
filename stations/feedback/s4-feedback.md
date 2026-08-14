# S4 feedback (live dry-run, closed 2026-08-07)

## Verdict (Daniel)

Landed, but **felt very low-level**: transactions, ordering, sequencing, errors,
absence of replies, timeouts — all at once. Every one of them was a lesson worth
having, so the fix is *presentation*, not scope.

**The most valuable internalized lesson, in his words:**

> "'Idempotency' is not something you just hand off, like *yeah, let's add
> idempotency*. It's a more complicated business that needs careful thought.
> Especially for AI-assisted devs: idempotency is something you still need to
> think about carefully, not tell the AI agent to 'add idempotency' and expect
> everything to just fix itself."

**This is the station's thesis and it should be stated as one.** S4 already
contains its own proof, produced live: Daniel implemented the whole feature
himself, correctly, from the design up — and his build still shipped a
**permanently poisoned key** on the declined path (Exchange 11), found by a test
he had not written yet. The feature "was added." It was still wrong. Put that on
camera in exactly that order: *the fix works → the labs pass → the gauntlet
passes → here is the test that says no.*

**Pairs with S3's AI advisory to make a course through-line:**
- **S3:** hand tedious *environment* failures to your agent (Docker API drift,
  Node PATH shims, stale daemons). They cost minutes and teach nothing.
- **S4:** do NOT hand off *invariant* decisions. "Add idempotency" is not a task,
  it is four decisions (where the key is claimed · what a retry of a failure
  means · which outcomes are terminal · which uncertainty is held) and each one
  has a wrong answer that passes every demo.

Name the boundary explicitly: **delegate the yak-shave, own the invariant.**

## Three focus shifts (incorporate into recording)

1. **Diagrams, per property.** Still very code-heavy. Daniel: "needs diagrams to
   prove each transaction-related property." Visual plan below (D1–D6) — each one
   proves a *specific* claim, not decoration.
2. **Split the recording.** ~4 hours end to end (including the pre-clear
   context). Two sessions: **A — the break and the argument** (§1–§3 + the two
   green lights + the branch questions, ending on "the client names the intent");
   **B — the build and the proof** (commits A–C, the labs, §7, §8, §9). A is
   design, B is mechanics; S3's "design first, then mechanics carry weight"
   verdict is satisfied by the split rather than by trimming.
3. **Prescribe the code; grade the decisions.** *Format win, Daniel's words:*
   "the code walk was better than previous stations because you told me what code
   to write and in what place (rather than let me guess the code) and it worked
   from the first try." This confirms S1's principle in a sharper form: **the
   student's sweat belongs on judgment, never on guessing an API.** Questions
   before every decision; full end-state code for every keystroke.

## Visual plan (D1–D6) — each diagram proves one claim

- **D1 — belief vs. state.** Two parallel timelines: the partner's log (two
  timeouts, "nothing happened") against the server's (two bookings, two charges).
  Proves: the bug lives *between* belief and state; nothing raced.
- **D2 — the checkout's transaction anatomy.** txn 1 (key claim **first**, then
  inventory) | charge (outside any txn) | txn 2 (payments + CONFIRMED + response
  bytes). Proves: the dedup shares fate with the effect.
- **D3 — the key's four exits.** claimed → completed(201) / released(409 claim
  conflict) / released(402 decline) / **held**(502 unknown). Draw the fifth,
  crossed out, labelled **"claimed forever = the poisoned key."** Proves: a key
  must reach a terminal state on every path; holding is a decision about
  uncertainty, never a forgotten branch.
- **D4 — the wait you don't write.** Two concurrent inserts on the unique index;
  the second one **blocks**, then branches: winner commits → loser replays;
  winner rolls back → loser becomes winner. Proves: the dedup barrier is free and
  a `SELECT` cannot have it.
- **D5 — three places to claim the key**, with each failure sequence overlaid:
  filter (both callers see nothing) · service-top (same race, one layer down) ·
  inside txn 1 (correct). Proves: "the door knows the key exists; only the
  transaction knows what the key means."
- **D6 — the hops.** client → us → gateway, with the keyed hop marked and the
  unkeyed hop marked. Proves: §7 is not a sibling failure, it is the same disease
  one hop down, and we shipped one of two idempotency stories.

## Content fixes (adopted live, credited to Daniel)

- **§7 reframed:** not "the uglier sibling" but **the same disease, one hop
  further down** — S4 opens with *the client stopped listening*, §7 is *we
  stopped listening*. Leads directly to D6 and to S5.
- **"Reads as fraud vs. reads as a bug"** (Daniel's framing, replaces the
  teacher's operational-cost version) for "which is worse: charged twice, or
  charged once with nothing to show?" A bug costs money and an apology; fraud
  costs trust, and trust is not refundable. **The strongest argument in the
  course for why S5 is not optional polish.**
- **"Conformance is not correctness"** — partner-sim exits **0** with 4,029 shape
  checks passed while the customer is robbed. Two independent green lights (the
  contract test AND the client's retry policy working as designed) sitting on top
  of a double charge. Required beat; show the exit code.
- **The response taxonomy asked as a question** ("what are the possible answers
  to a keyed request?") — Daniel produced fresh/replay/in-flight/error unprompted,
  which mints §6.1's state machine from the student instead of from a slide.
- **The key is a receipt, not just a dedup token.** Idempotency guarantees *at
  most one execution*, NOT that the client learns the outcome — but because the
  stored response is durable, the outcome stays *recoverable*. Reframes the
  client's retry budget as a business decision and makes key GC a product
  question ("how long may a partner redeem a receipt?"), not a cleanup chore.
- **The heuristic dies twice.** Query 2 of `double_charge.sql` is the *same*
  similarity heuristic rejected as design option (b): it can flag, never rule.
  Detection needs an authority — the intent's name (post-S4 invariant) or the
  other ledger (S5). Script the callback.
- **Pay-per-use placement (§8).** The frozen keyless baseline moved 113.0 →
  113.24ms: the feature costs *nothing* to traffic that doesn't use it, because
  the claim is inside txn 1 and only when a key is present. A filter would have
  taxed 100% of booking traffic. Correctness placement and cost placement were
  the same decision.
- **Predict-first must be answerable.** Never ask for a number whose inputs are
  not on screen (Daniel refused, correctly). Run `BOOK=0` first, or ask for the
  *shape* ("equal, double, or unrelated to the intent?").
- **Q7 as a graded question** ("what does Postgres do with the second INSERT?").
  "It errors" is the intuitive answer and it is *load-bearing wrong* — a student
  who believes it will claim the key in its own transaction "to avoid the error",
  which is the exact non-atomic design the station exists to kill.
- **The S2-does-not-cover-S4 beat must be a question, not a statement.** Daniel —
  who had already written the correct code — still reached for `uq_booking_seats_
  seat` and the 422 under pressure. S2 protects *a seat*; S4 protects *an
  intent*; two invariants, two constraints, one mechanism.

## Defects found live

- **⚠ FORMAT RULE (Daniel's, course-wide): never hand the student an inline
  multi-command bash blob.** If a point needs more than one command it needs a
  **lab script** — committed, named, re-runnable, printing its own verdict.
  Untypeable on camera, unusable at home. S4 violated this twice.
- **⚠ No lab for the concurrent-same-key case.** The station's central mechanism
  (claim atomic with effect) had no watchable proof: `IdempotencyIT`'s 16-thread
  barrier is inside JUnit, and the gauntlet's "retry storm" is **sequential** —
  it proves replay, not convergence. **FIXED: `labs/s4/retry_storm.sh`** (N
  simultaneous requests, one key; per-request status/elapsed/replayed, then the
  DB's vote). The **elapsed column is the teaching payload** — losers finish
  ~35ms behind the winner, which *is* the 40ms poll tick, making the wait visible
  without opening the code.
- **⚠ §7 was prose, not a script**, and left a 3-second gateway knob for the
  student to remember to reset. **FIXED: `labs/s4/unheard_charge.sh`** — one
  command, prints LEDGER 1 (us) and LEDGER 2 (gateway) side by side, restores the
  knob via an EXIT trap. Worked first run.
- **⚠ `double_charge.sql` query 2 was time-scoped by luck.** The `interval '1
  hour'` recency filter means the break's pair is *still returned* when the fix
  demo runs 20–40 minutes later — the station's climax would look like a failure.
  Daniel survived it only because his break and fix were 73 minutes apart.
  **FIXED: narrowed to `interval '5 minutes'`** with the constraint documented
  (the window must be shorter than the gap between the two demos).
- **⚠ GNU-isms break macOS students.** `date +%s%N` printed a literal `N` and
  killed the whole elapsed column in `retry_storm.sh`; the same expression in the
  tagged gauntlet's `GKEY` fails **silently** (still-unique string, weapon still
  passes, code still broken). **Audit every lab in every station for `date +%s%N`
  and friends.** Fixed with `curl -w '%{time_total}'` and `$(date +%s)-$$`.
- **⚠ `grep -lic`** (mutually exclusive flags) reported "15 of 8". Fixed to
  `grep -il … | wc -l`.
- **⚠ The tagged gauntlet crashes on a seeded-out DB.** `BODY4`/`EV4` are defined
  inside the retry-storm `else` branch but used unconditionally by the next two
  weapons; under `set -u` the run **dies at weapon 7** instead of reporting three
  honest failures. Target lookup hoisted, each weapon guarded. **A regression
  arsenal that crashes tells you nothing — audit the other stations' weapons for
  the same shape.**
- **⚠ Undocumented gauntlet↔seed coupling:** the S4 weapons hardcode
  `tk_live_tickethub_c8f2a9d4e61b7305` and `tk_live_retired_partner_00000000`.
  Belongs in the station notes.
- **Systemic (third station running): s3..s4 is ONE squashed commit** (`a73c688`);
  the three-commit story exists only in the walkthrough. Same decision still
  pending repo-wide: re-author the tags as real commit sequences, or reword every
  station doc to "one tag per station; the story lives in the walkthrough."
  Mitigated this run by writing the full A/B/C write order + code into
  `s4-dryrun.md`'s appendix (2,172 lines) — **that appendix should become the
  chapter's companion artifact**, since it is exactly the "tell me what to write
  and where" format Daniel called out as the improvement.

## Dry-run calibration numbers (Daniel's machine)

- **Break:** bookings **4558 + 4559**, both CONFIRMED + SUCCEEDED, **506ms** apart
  (ref 497ms), **49,200 minor units paid for a 24,600 intent** (ref 45,600 /
  22,800), event 22, service account customer 201. partner-sim: **exit 0**, 4,029
  shape checks passed.
- **retry_storm.sh 8:** winner 1524ms, losers 1558–1559ms (**+35ms = the 40ms
  poll tick**), 7 of 8 replayed, all **201**; 1 booking, 1 charge, 1 ticket, 1 key
  row, 1 distinct body.
- **Fix (partner-sim, 600ms × 4 attempts vs 1500ms gateway):** attempt 3 → 201,
  booking **4562**, 28,600 minor units, replay audit byte-identical; smoking-gun
  query 0 rows.
- **Unheard charge:** booking **4563** PENDING, 14,300 minor units, 0 payment
  rows, key held; gateway log `reference=booking-4563 -> SUCCEEDED`.
- **Tests 34 green** (after fixing the poisoned key). **Gauntlet 9/9.**
- **Baseline (2m, 20 rps browse + 5 rps book, keyless):** create_booking p95
  **113.24ms** (S3 113.0), availability **8.18ms**, event_detail **4.60ms**,
  list_events **2.52ms**, login **13.17ms** (ref 51.3 — PBKDF2 machine
  divergence), http_req_failed **0 / 8,428**, checks 100% (7,801),
  booking_created 600, booking_conflict 1.

## Timing

~4 hours end to end. Recommend the two-session split (design / build). Candidates
for compression: commit A (partner auth) is the least contested material in the
station — it can be show-and-walk at speed, with the 401-vs-403 beat and the
PBKDF2-vs-SHA256 beat kept and the rest jump-cut.
