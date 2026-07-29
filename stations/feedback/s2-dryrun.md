# S2 dry-run transcript — teacher walkthrough + Daniel's responses

Station: S2 — The Last Seat. Student starts on the s1 state (with his
Testcontainers-2.0.5 fix cherry-picked), catalog seeded.

---

## Exchange 1 — the requirement + predict-first

**Teacher:** Requirement in one sentence: *sell out cleanly — the last seat
goes to exactly one person.* Callback to S1's parting line ("we proved the
model is right for writes; we have not proved the writes are right").
Predict-first question posed before touching anything: **where exactly does
concurrent booking break?** — name the file, the method, and the moment two
simultaneous buyers make something untrue.

**Daniel:** Found the two transactions; argued the race CAN'T happen ("check +
mark sold in one go" inside the claim txn); worried instead about payment
failure not releasing seats.

## Exchange 2 — the misconception + detonation

**Teacher:** Decline path IS handled (S0 demo callback); parked "what if the
gateway never answers." Core correction: **a transaction promises atomicity,
not that the world holds still** — at READ_COMMITTED a SELECT takes no locks;
two claims interleave; "in one transaction" serializes nothing between buyers.
Handed the weapons (extracted from s2 tag: burst.sh, anomalies.sql,
shrink_section.sql) — stay on s1, weapons from s2 are code-agnostic.

**Daniel:** conceded the assumption ("atomicity not synchronization").
Burst result: **4 × 201, 26 × 409 — seat 2773 sold 4 times, $1,040 charged**
(ref machine: 10 owners). Revised diagnosis: claimInventory has no locking.

## Exchange 3 — reading the small break + standing predict

**Teacher:** Why 4 not 30: the window is the ~ms claim txn, shuts at first
COMMIT; the 26 409s are latecomers whose checks ran after a commit —
**"races are reproduced by simultaneity, not by volume."** Precision upgrade:
unlocked read (findByIdsWithPrice) + unguarded write (markSold by id,
overwrites SOLD silently) + non-unique booking_seats index = nobody ever told
the database the invariant. Predict-first: standing has no shared row — can it
oversell?

**Daniel:** predicted YES (multiple clients read capacity, insert rows).
Standing burst: 8 × 201 into 3 remaining (qty 2) → **86 into 73, oversold by
13** (8×2=16 into 3 slots). Crowd (race.js 30s): **1,432 bookings @ 48/s,
http_req_failed 0.00%** — dashboards green. Aggregate: **405 double-sold
seats, 514 excess (~36% phantom)**.

## Exchange 4 — naming + the non-fix

**Teacher:** Named the classes: seats = lost update; standing = **write skew**
(no row touched twice — only the SUM is criminal). Storefront shows "0
remaining", never −13 — the S0 clamp means the UI cannot display an oversell;
only data tells the truth. Phantom-throughput beat: success metrics count the
disaster AS success. Non-fix question: why doesn't "check again before
insert" work?

**Daniel:** "you still don't have any locking. you can check as many times as
you want" ✓ — sharpened to: any number of checks happens before your commit;
the two escapes are (1) tell the DB the invariant, (2) serialize the writers.

## Exchange 5 — commit A, written by the student

**Teacher:** ⚠ found live: **s2.md promises two commits but the repo has one
squashed commit (222458f)** — logged for s2-feedback. Daniel opted to WRITE
commit A himself (branch my-s2 off s1). Guided spec: AppConfig knob
(collect-then-die validation), BookingService claim-txn isolation +
translateClaimFailure (40001/40P01 → BOOKING_CONFLICT "nothing was charged —
retry"; 23505 → SEAT_ALREADY_SOLD), CompositionRoot wiring. SQLSTATE taught
(5-char standard codes, class 40/23; match codes never message text; JDBI
wraps SQLException → walk the cause chain).

**Daniel's three bugs (all field-caught, now in s2.md as expected student
bugs):** (1) try/catch inside the txn callback — misses commit-time 40001;
(2) unwrap loop NPEs when no SQLException in chain (kills every business
409); (3) `return new RuntimeException(cause)` — wraps, so ErrorMapper 500s
everything and the mapping is discarded.

## Exchange 6 — the ladder

**Daniel's predictions:** RR: seat 1 winner, standing everyone commits ✓✓;
SER: one winner each ✓.
**RR results:** seat race dead (0 rows); standing **oversold by 17** — write
skew invisible to snapshot isolation (the exam-worthy fact). **SER:** both
protected; "409s the invalid standing requests too."

## Exchange 7 — commit B, written by the student

**Teacher:** corrected "RR is enough for seats" → he was already holding the
answer: **unique index** (optimistic coordination — told the DB the
invariant; enforced at any isolation, free). "Check for uniqueness" →
**repair first**: CREATE UNIQUE INDEX refuses over 405 violations; dedupe
keeps earliest sale ("production would owe refunds; we owe a DELETE").
Standing lock target = **the section instance row** (S1's gift): findByIds →
findByIdsForUpdate with `order by sec.id for update of sec` (of sec: outer-
join trap; order by: deadlock prevention). Optimistic vs pessimistic named:
the only two strategies that exist; choose by conflict rarity. Isolation back
to READ_COMMITTED (knob stays — documented flag-prune exception).

**Daniel:** built it; **0 rows / 0 rows from both anomaly queries, all tests
green** (LastSeatRaceIT pulled from tag).

## Exchange 8 — close

Gauntlet armed (first 3 weapons, re-run forever). Four zoom-out sentences
delivered (invariants+owners / coordination scope / contention is API /
broken systems look faster). Boss line + seeds (machines retry; timeouts vs
409; PENDING bookings still nobody's job). Station verdict: pending.
