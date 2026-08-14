# S4 dry-run transcript — teacher walkthrough + Daniel's responses

Station: S4 — Retries & the Money. Student starts on his my-s3 branch
(≈ s3 state: /v1 contract, cursor pagination, error catalog, partner-sim,
gauntlet 6/6, Testcontainers fix cherry-picked).

---

## Exchange 1 — the requirement + predict-first

**Teacher:** Orientation (per S3 feedback: place-in-the-story first) — S1/S2/S3
all moved the boundary of correctness *inside one process, one transaction*;
today the bug is not in our code. Then the requirement: the S3 partner is going
live with production client settings — a 500ms timeout and one retry — and wants
real credentials, not a demo customer's password. Predict-first, both halves
answered separately: **what happens to the customer's card when the timeout
fires mid-checkout and the client retries — and what does the partner's log say
happened?**

**Daniel:**
- "We don't know what happened — the customer's card may or may not have been
  charged multiple times while retrying."
- "The log says nothing. We might even deny the second request because on our
  end the first went through (eventually), and the partner says *failed* while
  our system says *success*."

**Grade: the hard half, right.** He led with the epistemic answer — *we don't
know* — which is the sentence the whole station exists to install. Most students
say "nothing bad, the first request failed"; the plan's §1 assumes that miss.
**Recording note:** script BOTH the naive prediction and this one; the strong
answer needs its own follow-up or the station's opening deflates.

**The correction — "we might deny the second request" is right by accident, and
only for seats.** That is *accidental natural idempotency*: a seated retry hits
the seat's SOLD status and gets a 409 — no double charge, but the customer is
told "already sold" about a booking **they own and paid for**. Standing capacity
has no such accident: nothing dedupes, so the retry books again and charges
again. Two flavors, one disease — **the server cannot tell a retry from a new
intent.** (Confirms gotcha 5: the break demo must use `STANDING=1`.)

**The belief-divergence half he named exactly right** and it becomes the
chapter's slide: partner log = *total failure, book nothing*; our DB = two
CONFIRMED bookings, two SUCCEEDED charges. The bug lives in the gap between the
client's belief and the server's state — nothing raced, nothing errored.

---

## Exchange 2 — the break, felt

**Teacher:** Two questions before typing. **Q1: you have already shipped commit
C — why can I still make this system double-charge?** **Q2 (predict-first):**
gateway at 1500ms, client aborts at 500ms, one retry — predict bookings rows,
SUCCEEDED payment rows, minor units paid vs intended, and partner-sim's output
and exit code.

**Daniel:** infra confirmed (tokens printed, Node ≥ 18, `labs/s4/` present). Q1
not answered. **Q2 refused, with a good reason: "I can't predict the numbers
because I don't have the inputs."**

> ⚠ **STATION FIX (adopted live).** The predict-first beat as written asks for
> *quantities* the student has no way to know — which event partner-sim picks,
> which section, the ticket price. Fix the beat so it is answerable: either
> (a) run partner-sim read-only first (`BOOK=0`) so the target event, section
> and price are **on screen** before the prediction, or (b) ask for the *shape*
> of the answer, not the digits: "how many bookings, how many charges, and is
> the amount paid equal to, double, or unrelated to the intent?" Prefer (b) for
> the recording, with (a) as the on-camera setup. Generalizes to every station:
> **never ask for a number whose inputs are not visible.**

**The break, run live:**

```
partner-sim → http://localhost:8080/v1 (book=yes)
  catalog: 50 events over 3 pages
  event 22 "Wren & Willow — World Tour": 1099/1853 available
  authenticated as a partner (static token)
  attempt 1: TIMED OUT after 500ms — retrying the SAME intent
  attempt 2: TIMED OUT after 500ms — out of retries

PARTNER-SIM OK — 4029 shape checks passed
```

```
 booking_id |  partner  |  status   | total_minor_units |  payment  |          created_at
------------+-----------+-----------+-------------------+-----------+-------------------------------
       4559 | TicketHub | CONFIRMED |             24600 | SUCCEEDED | 2026-08-07 08:29:28.413048+00
       4558 | TicketHub | CONFIRMED |             24600 | SUCCEEDED | 2026-08-07 08:29:27.906730+00

 first | second | customer | event | charged_each | customer_paid_total |       gap
-------+--------+----------+-------+--------------+---------------------+-----------------
  4558 |   4559 |      201 |    22 |        24600 |               49200 | 00:00:00.506318

 (query 3: PENDING with no payment row) — 0 rows
```

**Calibration vs. the reference machine:** same booking ids (4558+4559), gap
**506ms** (ref 497ms), **49,200 paid for a 24,600 intent** (ref 45,600/22,800 —
different event, same disease). Query 3 correctly empty: at 1500ms the gateway
is slower than the *client* but faster than **our** 2000ms server timeout, so
both charges completed. That is what §7 changes.

**The beat nobody scripted — and the best one in the station:**
`PARTNER-SIM OK — 4029 shape checks passed`, **exit 0**. The strict consumer
that caught S3's silent rename says the system is *fine* while the customer is
robbed of 24,600 minor units. Two independent "everything is green" signals —
the contract test AND the client's own retry policy behaving exactly as
designed — sit on top of a double charge. Mint it on camera:
**conformance is not correctness; a contract test checks the shape of the
answer, never the number of times the question was answered.**
**ADD TO s4.md §2** as a required beat (show the exit code).

---

## Exchange 3 — the branches, argued before typed

**Teacher:** Q1 (re-asked): you already shipped commit C — why did the break
still work? Q3: three candidate cures — (a) the client stops retrying,
(b) the server dedupes heuristically on customer+event+amount within N seconds,
(c) the client names the intent and we dedupe on the name. Pick and defend.

**Daniel:**
- Q1: "the partner didn't send an idempotency key."
- Q3: "(c) — the client sends the idempotency key as the intent id, and the
  server replies based on that: fresh booking, already booked, in-flight (no
  action), or a real error."

**Both correct, and Q3's answer is ahead of the plan:** he did not just pick (c),
he enumerated the **response taxonomy** — fresh / replay / in-flight / error —
which is s4.md §6.1's state machine stated as an API contract before any code.
**RECORDING NOTE:** promote this. Ask for the *taxonomy* explicitly ("what are
the possible answers to a keyed request?") — it produces the lifecycle diagram
from the student instead of from a slide, and it exposes in-flight as a distinct
outcome, which is the one students never anticipate.

**Q1 opens the property the plan never names: the fix is OPT-IN.** A client that
does not send a key gets no protection, and today the keyless path is the one
k6's baseline and the storefront use. Posed live as a new branch (see Exchange 4):
should `Idempotency-Key` be *mandatory* on money endpoints?

**What kills (a) and (b)** — taught, not asked (Daniel had already discarded
them): (a) is a fantasy — a timeout *demands* action, and every HTTP SDK ships
retry-by-default; you cannot buy correctness with a promise from code you do not
own. (b) guesses, and its false positives are indistinguishable from the truth:
a fan legitimately buying two identical standing tickets in two transactions is
byte-identical to a retry. **Heuristic dedup cannot tell a duplicate from a
repeat customer, because the difference is not in the data — it is in the
intent.** Only the caller knows whether two requests are the same wish, so the
identity must be minted there. That is the transferable law: Stripe's
`Idempotency-Key`, AWS `ClientToken`, GraphQL `clientMutationId`, offline-first
sync with client-generated UUIDs.

---

## Exchange 4 — where the key is claimed + the mandatory question

**Teacher:** Q4: three claim sites — (i) a filter in front of the controller,
(ii) the top of `BookingService.book(...)` before any transaction, (iii) the
first statement *inside* the claim transaction. Which did you write, and give
the concrete two-request failure sequence that kills the other two. Q5
(contested): should `Idempotency-Key` be **mandatory** on the booking endpoint?

**Daniel — Q4:** "The idempotency key is relevant in the context of txn1 (claim)
→ payment → txn2 (confirm), so I can't short-circuit in the controller unless I
move the whole idempotency check into the controller. Example: req 1 hasn't
failed, it's just taking longer, while req 2 is a retry of req 1 — req 2 will
return 'in flight' while req 1 [may have] failed. Same logic for any
single-status response to a retry of an existing key. Same for
pre-`BookingService.book()`; it's also a form of short-circuiting."

**Grade: a different — and genuinely good — argument from the scripted one.**
He attacks the door-check on **outcome coupling**: the correct answer to a keyed
retry is not knowable at the door, because it is a *function of where the
original request ended up* (fresh / replay / in-flight / released-after-decline).
A filter can only answer "seen / not seen", and "seen" is not an outcome. Naming
it: **the door knows the key exists; only the transaction knows what the key
means.** ADD to s4.md §3 — it is a stronger opening than the race argument
because it holds even single-threaded.

**What he did NOT reach — the killer, so it must be ASKED, not told:** the
concurrency sequence. Two requests carrying the same key arrive 1ms apart; both
read the key table in the filter, both see nothing, both proceed, both execute.
Check-then-act from S2, wearing a new hat. Teacher asked it as a follow-up
rather than delivering it (see Exchange 5).

**Daniel — Q5:** "Trade-off: mandatory forces clients to update (or crash) but
they always see the correct state of requests; optional leaves the double-charge
open for clients that don't send one. Inclined to pick optional."

**Right call. Two arguments he did not have, both taught:**
1. **Mandatory enforces *presence*, not *correctness*.** A client that generates
   its key *inside* the retry loop sends a fresh key per attempt, passes the
   mandatory check, and double-charges anyway. Presence is checkable at the
   door; intent-stability is not checkable at all. This is exactly why
   partner-sim generates the key per intent **outside** the loop — the one line
   that carries the chapter. Mandatory would buy a *false* green light: a third
   one, stacked on the two the break already produced.
2. **S3's timing rule now binds us.** At S3 commit A the hard cutover to `/v1`
   was legal because every consumer was first-party. It no longer is — the
   partner exists. Making the header mandatory is therefore a breaking change
   requiring the full protocol: notice → serve both roads → watch old-road
   traffic fall → deadline → change. **The course's own rule has grown teeth on
   the course.** Strong callback beat; ADD to §3.
   Resolution taught: enforce it **contractually** (partner onboarding +
   `docs/api.md`), not technically — revisit if a partner proves untrustworthy
   with it.

---

## Exchange 5 — the concurrency kill (the first wrong answer of the station)

**Teacher:** Q6 — keep the filter design. Two requests with the SAME key arrive
1ms apart. Walk them through statement by statement. Which S2 lesson did you
just re-derive?

**Daniel:** "Both arrive at `BookingService.book()`, both attempt to claim the
inventory. This is S2 — but S2 prevents double-booking. One should fail. I
tracked it in the code, it should throw `IdempotencyKeyReuseException`."

**Three errors, and they are the most instructive moment so far.**

1. **S2 does not save you, and he has already measured that.** S2's guarantees
   are *inventory-shaped*: `uq_booking_seats_seat` protects seat identity, the
   section row lock protects capacity. Two same-key requests for **standing**
   tickets do not collide on either — there is room for both. That is precisely
   the break he ran ten minutes earlier: bookings 4558 AND 4559, both CONFIRMED,
   both charged. **The evidence on his own screen refutes the answer.**
   Teaching move: don't argue — point at his own SQL output.
2. **Wrong invariant, therefore wrong index.** S2 protects *a seat*; S4 protects
   *an intent*. Two different invariants need two different unique constraints.
   The mechanism transfers, the constraint does not: `unique(idempotency_key)`
   claimed via `INSERT … ON CONFLICT DO NOTHING` is **S2's unique index promoted
   from seats to intents** — same weapon, new invariant.
3. **Wrong outcome: 422 is not what two identical retries deserve.**
   `IdempotencyKeyReuseException` (422) means *same key, DIFFERENT body* — a
   client bug that must be loud. Two identical concurrent requests are the
   normal, healthy case: they must converge on ONE execution, and the loser must
   **wait and replay the winner's bytes**, never be told it made a mistake.
   Confusing "duplicate" with "misuse" is the subtle bug this beat exists to
   catch.

**The second failure of a non-atomic claim (taught, and the deeper half):** if
the key is claimed in a filter or in its own transaction, the winner can claim
the key and then have its booking transaction roll back — **the key survives a
rollback the effect did not.** The intent never executed, and every retry is now
told "already done" forever. Claimed *inside* txn1, rollback releases the key for
free. That is the station's law:

> **The dedup must share fate with the effect.** A dedup check that is not atomic
> with the write has only moved check-then-act one layer up.

**RECORDING NOTE — keep this exchange verbatim.** A strong student who got
Q1/Q3/Q4/Q5 right still reached for the S2 index here. The scripted line
"promoted from seats to intents" is not a nicety; without it, students believe
S2 already covers S4. **Make it a graded question, not a statement.**

**Daniel's self-correction (same message):** "I might have tracked the code
incorrectly — the same request hash returns a replayed booking result with
identical bytes; only a *different* request with the same key returns 422. My
db-based store does have `on conflict (key) do nothing`." **His implementation
was right; his recall was not.** That is the finding worth keeping: under
question pressure a student who *wrote the correct code* still reached for S2's
seat index and the 422. The confusion is not in the typing, it is in the model —
which is exactly why the question must be asked out loud even of students whose
code already passes.

---

## Exchange 6 — ⚠ DEFECT + STATION UPGRADE: the storm had no lab

**Daniel's objection (verbatim):** *"don't give me that inline bash. I'm a
student that takes this course and can't type that bash in one go. Is there a
lab in s4 that can prove the point?"*

**He is right, and the audit confirms it.** S4's shipped proofs of the
concurrent-same-key case are:
- `IdempotencyIT.sixteenSimultaneousRequestsWithOneKeyExecuteExactlyOnce` —
  invisible on camera, inside JUnit;
- the gauntlet's "retry storm" weapon — **sequential**, two requests, one after
  the other. It proves *replay*. It does **not** prove convergence under
  concurrency, which is the property that kills the door-side check.

So the station's central mechanism — the claim is atomic with the effect — has
no runnable, watchable demonstration. S2 has `labs/s2/burst.sh` for exactly this
job; S4 shipped nothing equivalent.

**FIX SHIPPED: `labs/s4/retry_storm.sh`** (modeled on `labs/s2/burst.sh`; house
style, one command, no arguments required — it picks a standing section with
room by itself, gotcha 5 respected).

```bash
./labs/s4/slow_gateway.sh 1500
./labs/s4/retry_storm.sh 8
./labs/s4/slow_gateway.sh
```

It prints per-request status / **elapsed ms** / `replayed=` , then distinct
response bodies, distinct bookingIds, and the DB's vote (bookings created,
SUCCEEDED payments, standing tickets issued, idempotency-key rows). The
**elapsed column is the teaching payload**: the losers take the same time as the
winner because they are *parked*, waiting for an outcome that is not theirs —
the wait path is otherwise completely invisible. `labs/s4/README.md` updated
with the beat.

**FORMAT RULE (Daniel's, applies course-wide):** never hand the student an
inline multi-command bash blob to type. If a point needs more than one command,
it needs a **lab script** — committed, named, re-runnable, with its verdict
printed. Anything else is untypeable on camera and unusable at home.

### Exchange 6b — the storm, run (and two defects in the brand-new lab)

**Daniel's prediction:** one winner (201), one bookingId, "about 14 replayed";
all losers ~1500ms, waiting for the winner and returning its bytes.

**Result — the payload landed exactly as predicted:**

```
  distinct response bodies : 1
  distinct bookingIds      : 4560
bookings created for this event in the last 2 min | 1
SUCCEEDED payments on booking 4560               | 1
standing tickets issued to booking 4560          | 1
idempotency key rows for this key                | 1

VERDICT: 8 callers, one execution, one set of bytes.
```

Eight concurrent requests, **one** booking, **one** charge, **one** ticket,
**one** key row, and every caller holding byte-identical bytes. The door-side
check cannot produce this line; only a claim that is atomic with the effect can.

**⚠ Two defects in `retry_storm.sh` (written live, first run was Daniel's — both
fixed in-repo):**
1. **`date +%s%N` is GNU-only.** On macOS BSD `date` emits a literal `N`, so
   every arithmetic expansion died with `value too great for base` ×8 and the
   entire elapsed column — *the teaching payload* — was lost. **Fix:** let curl
   measure itself (`-w '%{http_code} %{time_total}'`) and convert with `awk`.
   Portable, and one fewer moving part. **Also fixed:** the key was built from
   the same broken expression (`storm-1786094275N`).
   **COURSE-WIDE:** audit every lab for `date +%s%N` and other GNU-isms —
   students are on macOS. Add to the lab-authoring checklist.
2. **`grep -lic` reported "15 of 8".** `-l` and `-c` are mutually exclusive;
   combined they produce nonsense. **Fix:** `grep -il … | wc -l` (count files
   that match, not matches).

Neither defect touched the verdict — the DB evidence and the byte comparison
were correct throughout. Worth saying on camera: **the instrument was broken and
the measurement still held, because the verdict was taken from the database, not
from the script's own bookkeeping.** Evidence beats instrumentation.

**Daniel's "about 14 replayed (7 + 7 retries)" needs the re-run to settle** —
with 8 requests the expected count is **7** (one fresh winner, seven replays).
Re-run pending after the fix.

**Also noted:** Daniel has not written `IdempotencyIT` yet — commit C's test
suite is outstanding. It is step C16 in the appendix; it lands at §8 with the
gauntlet.

### Exchange 6c — the re-run, and the number nobody expected

```
  request 2   status 201    1524ms  replayed=no      <- the winner
  request 1   status 201    1559ms  replayed=yes
  request 6   status 201    1559ms  replayed=yes
  request 5   status 201    1559ms  replayed=yes
  request 8   status 201    1558ms  replayed=yes
  request 7   status 201    1559ms  replayed=yes
  request 4   status 201    1559ms  replayed=yes
  request 3   status 201    1559ms  replayed=yes

  responses marked replayed: 7 of 8      (prediction: 7 ✓)
  booking 4561: 1 booking, 1 SUCCEEDED payment, 1 standing ticket, 1 key row
```

**The gift in the data: the losers finish 35ms behind the winner.** The poll
interval is 40ms. That gap *is* the poll tick, measured — the losers wake on the
first poll after the winner's settle transaction commits. Nothing in the plan
predicted a number this legible. **ADD to s4.md §6.5** as the "read the latency
column" beat: it makes the waiting mechanism visible without opening the code,
and it turns the 40ms constant into a felt design knob (poll interval trades
wasted DB queries against replay latency; `LISTEN/NOTIFY` would trade the other
way).

**Second gift: every response is 201, including the seven replays.** The replay
carries the winner's *stored status code*, not a 200 — the retry genuinely
cannot tell the difference, which is the contract. `Idempotency-Replayed: true`
is a diagnostic hint, deliberately not a semantic difference. Say it out loud;
students expect 200 and the reason they are wrong is the whole design.

**Daniel on the wait (asked: there are two waits, only one is your code):**
"The wait is in `BookingService`, the semi-busy wait in a while loop… the total
deadline is 1s + the payment gateway timeout in config (2s), so the losers
return 201 within ~1500ms as the original has time to finish."

**Correct on his own code, and he found the bound.** He did **not** find the
other wait — see Exchange 7. It is the load-bearing one.

---

## Exchange 7 — the wait you don't write

**Teacher:** Q7 — request 1 wins, its txn 1 is open, the key row is inserted but
not committed. Request 3's `INSERT … ON CONFLICT DO NOTHING` runs at that exact
moment. What does Postgres do with it? (It returns neither "conflict" nor
"inserted.") Follow-up: if request 1's txn 1 then rolls back, what happens to
request 3?

**Daniel:** "I think it should error, because it's trying a claim on the
just-inserted idempotency key which is a pk in the table." Follow-up: "if txn 1
rolls back, request 3 should just run fresh. If there's a legit failed claim on
the seat, request 3 should fail in the same way."

**Follow-up right, Q7 wrong — and in the most useful direction.** He derived the
*consequence* (rollback ⇒ the next caller runs fresh) without the *mechanism*.
The mechanism is: **request 3's INSERT blocks.** Postgres cannot rule on
uniqueness while the first transaction is undecided — the answer literally does
not exist yet — so the second inserter takes a lock on the tentative tuple and
**waits for txn 1 to commit or abort**, then:
- txn 1 commits ⇒ conflict is real ⇒ `DO NOTHING` inserts 0 rows ⇒ request 3
  takes the loser path (find → replay / wait);
- txn 1 aborts ⇒ no conflict ⇒ request 3's insert **succeeds** ⇒ request 3
  becomes the winner. Exactly the "runs fresh" he predicted, with nobody having
  written a line of release logic.

**That block IS the dedup barrier.** It is what makes "both callers look and
both see nothing" structurally impossible — the very failure that kills the
door-side check. And the student does not write it, own it, or configure it: it
falls out of the unique index. Three properties from one statement (s4.md §6.3):
atomic winner selection · concurrent duplicates *wait* · rollback releases for
free. **Daniel derived 1 and 3; the middle one is the one that must be taught.**

**RECORDING NOTE — make Q7 a graded question.** "Error" is the intuitive wrong
answer and it is *load-bearing wrong*: a student who believes the second insert
errors will write a catch-and-retry path that does not need to exist, or worse,
conclude the key must be claimed in its own transaction "to avoid the error" —
straight back to the non-atomic design the station exists to kill. Also flag
gotcha 3 here: under `REPEATABLE READ` the same collision can surface as a
40001 instead, which S2's translation already turns into a retryable 409.

---

## Exchange 8 — the fix, felt (and the property the plan under-teaches)

**Teacher:** same attack, keys on: `CLIENT_TIMEOUT_MS=600 RETRIES=3`, gateway at
1500ms. (1) Which attempt returns a booking and why that one? (2) With the
ORIGINAL break settings (500ms, 1 retry) and keys on — is the customer safe? Is
the partner happy?

**Daniel:** (1) "The 3rd attempt returns success, because the server does process
the first request and it will only produce the correct result about 300ms before
the third attempt. The server sees a retry and returns identical bytes to the
first response (which the client ignored)." (2) "The server succeeds and the
client says timeout. The customer is charged and — from our side — correctly owns
the booking, but the customer sees nothing. The partner also sees nothing, but
the responsibility shifts to them."

**Both right, and (2) is the answer the recording plan does not currently make.**
Arithmetic checks out: attempts fire at 0 / 600 / 1200 / 1800ms, the winner
settles at ~1550ms, so attempt 3 (window 1200→1800) collects at ~1590ms — a
~350ms margin. Gotcha 8 is exactly this sum; 500ms × 2 attempts (max 1000ms)
never reaches 1550ms, which is why the original settings still end in silence.

**The distinction to mint on camera — Daniel drew it unprompted:**

> **Idempotency does not guarantee the client learns the outcome. It guarantees
> at most one execution.** Money safety and answer delivery are two different
> properties, and the key only buys the first one directly.

**But it buys the second one indirectly, and that is the beat to ADD:** because
the key is a durable row holding the stored response, the outcome is not merely
"safe", it is **recoverable**. The partner can send the same key an hour later
and receive the original bytes. **The idempotency key is not just a dedup token
— it is a receipt.** That reframes the client's retry budget as a business
decision ("how long am I willing to keep asking before I go look it up?") rather
than a network tuning constant, and it is the honest answer to Daniel's
"responsibility shifts to them": the partner's obligation is to *keep the key*.
It also explains why the missing expiry column matters (s4.md §6.2 calls key GC
"honest future work") — **a receipt with no retention policy is a receipt that
becomes a liability**; how long a partner may still redeem a key is a product
decision, not a cleanup job.

**RECORDING NOTE:** ask question (2) explicitly. It is the cleanest separation of
*at-most-once execution* from *at-least-once delivery of the answer* in the whole
course, and Daniel produced it from the arithmetic alone.

### Exchange 8b — the fix, measured

```
  attempt 1: TIMED OUT after 600ms — retrying the SAME intent
  attempt 2: TIMED OUT after 600ms — retrying the SAME intent
  attempt 3: 201 — booking #4562
  booked #4562 for 28600 minor units (keyed)
  replay audit: byte-identical response, no second booking, no second charge
  /me/bookings lists 5 booking(s)
PARTNER-SIM OK — 22643 shape checks passed

smoking-gun query: 0 rows          unheard-charge query: 0 rows
```

Attempt 3 collected attempt 1's outcome; the arithmetic held on his machine.
Reference machine booked 4560, Daniel booked **4562** (4560/4561 were consumed by
the two `retry_storm.sh` runs — worth noting in the notes so the recorded ids
don't have to match).

**⚠ LAB DEFECT — the "zero rows" proof is time-scoped, and it survived by luck.**
`double_charge.sql` query 2 filtered on `created_at > now() - interval '1 hour'`.
Daniel's break ran at 08:29 and his fix demo at 09:42 — **73 minutes apart**, so
the break's pair (4558+4559) had just aged out of the window. Recorded on camera
at a realistic pace, the break and the fix demo are ~20–40 minutes apart, and
**query 2 would still return the break's pair**, making the fix look broken at
its climax. **FIX SHIPPED:** window narrowed to `interval '5 minutes'` with a
comment explaining the constraint (the window must be shorter than the gap
between the two demos). Long enough to read the break's output; short enough that
the pair is gone when the keyed run is measured.

**The beat hiding in his money trail (ADD to s4.md §6.5):** the first query still
lists 4558 and 4559 — CONFIRMED, SUCCEEDED, **49,200 taken for one 24,600
intent**. The fix is live and the crime is still on the books.

> **Fixing forward does not un-take money.** The keys stop the *next* double
> charge; they have nothing to say about the one already in the ledger.

That is a two-question beat for camera — *who refunds 4559, and how did anyone
find out?* — and it is the cleanest possible on-ramp to §7 and to S5:
reconciliation is not only for money the gateway took and we never heard about,
it is for every row where our ledger and the customer's bank disagree. Nobody
gets paged for a booking that succeeded twice; that is what makes it expensive.

---

## Exchange 9 — detection, and why the heuristic dies twice

**Teacher:** Q8 — who refunds 4559, and how would anyone have found out? No alert
fired, no test failed, `http_req_failed` was 0, partner-sim exited 0. The
customer's bank statement is the only place this is visible. What would you build
to find these without a complaint?

**Daniel:** "Basically a similar script to what we have for detecting double
bookings."

**Right form, wrong authority — and the correction closes a loop from Exchange
3.** The S2 anomaly sweep works because it tests an **invariant**: a seat cannot
have two owners; that is structural, and a violation is a *fact*. Query 2 of
`double_charge.sql` tests a **similarity**: same customer, same event, same
amount, within 10 seconds. That is the *identical heuristic* we rejected as
design (b) for dedup — and it fails for the identical reason: a fan legitimately
buying the same standing ticket twice in ten seconds is byte-identical to a
double charge. **A self-join over our own database can flag; it can never rule.**

> **Invariant-based detection is precise; similarity-based detection is
> guesswork. The heuristic we refused to trust with the fix cannot be trusted
> with the audit either.**

**And the resolution is the station's own machinery.** Detection needs an
authority, and there are exactly two candidates:
1. **The intent's name.** Post-S4 the invariant exists — *one key, at most one
   execution* — and the unique index enforces it by construction, which is why
   there is nothing left to detect on keyed traffic. On keyless traffic there is
   no name, therefore no invariant, therefore **no detection is possible at all**,
   only guessing. Land it as: **the fix did not merely prevent the bug, it made
   the bug detectable — by giving the intent a name. Where there is no name,
   there is no audit.**
2. **The other ledger.** Our database vs. the gateway's record of charges. Two
   independent books, and the truth is their *agreement*. That is reconciliation,
   and it is S5 — and §7 is about to show the case where it is the ONLY
   authority, because our side has no row at all.

**Second half Daniel did not address, worth one line on camera:** a query is not
a control. A detector needs a schedule, an owner, and a defined action when it
fires. `labs/` holds queries a human runs; production needs the same query with
a cron, a page, and a refund runbook. Name the gap, don't build it (S6 owns
"how you know it's broken").

**RECORDING NOTE:** this exchange is the payoff for asking Q3's option (b)
earlier. Same heuristic, refused twice, for the same reason — once as a fix, once
as an audit. Script the callback explicitly.

---

## Exchange 10 — §7, the unheard charge

**Teacher:** gateway slower than OUR timeout (`payment.timeout-ms` = 2000).
Predict: (1) what the request returns, (2) what is in `bookings` / `payments`,
(3) what happens to the key — released or held, and justify it, (4) did the money
move?

**Daniel — 4 for 4:** "(1) 502, the gateway is deemed unavailable. (2) booking is
inserted, marked PENDING. (3) held. (4) we don't know, needs reconciliation."

**Clean sweep, including the one students miss (3).** Worth pressing on camera
for the *reason*, not just the answer: the key is held **because the outcome is
genuinely unknown** — the money may have moved after we hung up. Releasing it
would invite a retry that could charge a second time; the double charge would
return through the back door of "helpful" cleanup. **Holding is the system
refusing to lie.** And (4) is the sentence: the honest answer to "did the money
move?" is *we don't know*, which is a legitimate state a serious system is
allowed to be in — as long as it is *recorded* as unknown rather than guessed.

**⚠ SECOND INSTANCE OF THE SAME DEFECT — §7 was prose, not a script.**
`labs/s4/README.md` gave §7 as "book once with a key -> …; retry same key -> …"
in comments, i.e. exactly the untypeable inline sequence Daniel objected to in
Exchange 6, and it also required remembering to reset the knob afterwards.
**FIX SHIPPED: `labs/s4/unheard_charge.sh`** — one command: slows the gateway,
books with a key, retries the same key, prints **LEDGER 1 (what we know)** and
**LEDGER 2 (what the gateway knows)** side by side, and restores the knob via an
EXIT trap so a mid-demo Ctrl-C cannot leave a 3-second gateway behind for the
next lab. README updated; the by-hand version is kept underneath for viewers who
want to watch each step.

**PATTERN — add to the lab-authoring checklist:** every station's demos should be
audited for (a) inline multi-command sequences that belong in a script, and
(b) knob-setting demos with no restore-on-exit. S4 had two of the first and one
of the second.

### Exchange 10b — both ledgers, on one screen (new lab, worked first run)

```
  attempt 1 -> 502 PAYMENT_UNAVAILABLE
  attempt 2 -> 409 IDEMPOTENCY_KEY_IN_FLIGHT

=============== LEDGER 1: what WE know ===============
booking 4563: PENDING, 14300 minor units
payment rows on booking 4563: 0
idempotency key rows (held, not completed): 1

=============== LEDGER 2: what the GATEWAY knows ===============
charge pay_05ad3709f3c5406ba671 amount=14300 reference=booking-4563 -> SUCCEEDED
```

Predictions 1–4 all confirmed. `unheard_charge.sh` worked on its first run
(unlike `retry_storm.sh`); the knob restored cleanly.

**The framing that beat the plan's, and should replace it in §7:** the plan
presents this as "the uglier sibling". It is better presented as **the same
disease, one hop further down**. S4 opened with *the client stopped listening*;
§7 is *we stopped listening*. Identical mechanism, identical epistemics, one leg
of the journey later — and the reason our fix does not reach it is that the fix
lives on the client→us hop only. **Every hop in a distributed call chain needs
its own idempotency story, and we have shipped exactly one of them.** That is a
far stronger transition to S5 (and to the us→gateway key that S5 buys) than
"here is a worse thing".

**The comparison question to add (Daniel not yet asked):** *which is worse — the
customer charged twice, or the customer charged once with nothing to show?* The
double charge is louder, self-reporting (the customer complains), and fully
refundable. The unheard charge is silent, holds inventory hostage (that PENDING
booking is sitting on a standing ticket — registry #5, S5's other detonation),
and the customer has no artifact to complain *about*. **The quieter failure is
the more expensive one.** Ties the station's opening — two green lights over a
double charge — to its ending: this failure does not even produce a wrong answer,
only an absent one.

**Q9 asked; Daniel's framing is better than the teacher's and replaces it:**

> "It's worse that the customer was charged but has nothing to show — **it reads
> as fraud**. Charging twice for the same booking **reads as a bug**."

That is the sentence for the slide. The teacher's version (louder vs. quieter,
self-reporting vs. silent, refundable vs. inventory-holding) is all operational
cost. Daniel's is the *customer's* reading, and it is the one that actually
prices the failure: a bug costs money and an apology; **fraud costs trust, and
trust is not refundable.** ADD to §7 and to §9's zoom-out — it is the strongest
argument in the course for why reconciliation (S5) is not optional polish.

---

## Exchange 11 — the poisoned key (a REAL bug, found by the test he hadn't written)

Daniel wrote `IdempotencyIT`; 6 of 7 green. The failure:

```
aDeclinedPaymentUnburnsTheKeySoTheRetryIsAFreshAttempt
  declined = terminal, no money moved — the key is released
  expected: <0> but was: <1>
```

His decline path:

```java
jdbi.useTransaction(handle -> {
    payments.insert(handle, claim.bookingId(), claim.total(), "DECLINED", charge.paymentId());
    bookings.updateStatus(handle, claim.bookingId(), BookingStatus.FAILED);
    if (!seatIds.isEmpty()) seats.markAvailable(handle, seatIds);
    bookings.deleteTicketLines(handle, claim.bookingId());
});
```

**Daniel:** *"should I really release the idempotency key?"*

**The honest answer is that both designs are defensible — but his code is
neither of them, and the gap is a real bug.**

- **Design A (this course):** release on terminal no-money outcomes. The key
  names a *purchase*; a declined purchase did not happen, so the key is free and
  the retry is a fresh attempt (customer fixed their card).
- **Design B (Stripe):** store the terminal error as the key's completed outcome.
  Retries replay the 402 verbatim; a new attempt requires a new key. The key
  names a *request execution*, and an execution that ended is over.

**His build does neither: the key row stays `claimed` with `status_code` null,
forever.** No release, no stored response. Consequence — and this is the bug —
any retry of that key finds a claimed-but-incomplete row, waits out the bounded
poll, and returns **409 IDEMPOTENCY_KEY_IN_FLIGHT** — permanently. The intent is
unresolvable by any client action, and nothing in the S4 build ever cleans it up
(the sweeper does not exist until S5). **A poisoned key: an intent that can never
be retried and never be completed.**

**Why the test caught it and the labs did not:** every lab exercised the *happy*
and *unknown* paths. The declined path is the third terminal outcome and the only
one where "do nothing" looks locally reasonable — the booking is FAILED, the
payment row says DECLINED, the seats are back. Everything is tidy *except* the
key. **Tests find the paths demos don't walk.**

**RECORDING NOTE — this is the argument for §8 existing at all.** The station's
felt evidence (partner-sim, retry_storm, unheard_charge) all passed on a build
with a permanently stuck failure path. Show the failure on camera, then show the
decision. Also: it justifies the plan's gotcha 6 (the memory store must be
released explicitly on every failure path) as the *same* class of oversight.

**Design principle to mint here:** a key must reach a terminal state on **every**
path out of the service. Enumerate them out loud — success / decline / claim
conflict / gateway unknown — and state each key outcome: completed(201) /
released-or-completed(402) / released / **held on purpose**. The one that is
allowed to stay claimed is the *unknown*, and only because holding it is the
honest answer. **"Claimed forever" must be a decision about uncertainty, never a
forgotten branch.**

**Resolution:** Daniel took Design A (release on decline), applied
`idempotency.release(handle, idempotencyKey)` inside the decline transaction.
**34 tests green, gauntlet 9/9.** The three S4 weapons were pasted with two
hardening deviations from the tagged version (see Exchange 11b).

### Exchange 11b — two defects in the tagged gauntlet code (fixed before hand-off)

1. **`GKEY="gauntlet-$(date +%s%N)"`** — the same macOS GNU-ism, but here it fails
   **silently**: the key becomes a string containing a literal `N`, still unique
   enough per run, so the weapon *passes while carrying broken code*. Silent is
   worse than crashing. Changed to `$(date +%s)-$$`.
2. **`BODY4` and `EV4` are defined inside the retry-storm `else` branch**, but the
   key-reuse and stranger-at-the-gate weapons use them unconditionally. Under the
   file's `set -u`, a seeded-out database makes the gauntlet **die at weapon 7**
   instead of reporting three honest failures. Target lookup hoisted above all
   three weapons; each guarded independently. **A regression arsenal that crashes
   tells you nothing** — audit the other stations' weapons for the same shape.

---

## Exchange 12 — the price, measured

**Q10:** should `create_booking p95` move against S3's 113.0ms, and *why does the
answer matter more than the number?* **Daniel:** "I anticipate no movement."

**Correct — 113.24ms.** Full run, 2m, 20 rps browse + 5 rps book:

| metric | S3 | S4 (reference) | S4 (Daniel) |
|---|---|---|---|
| create_booking p95 | 113.0ms | 116.7ms | **113.24ms** |
| availability p95 | 13.4ms | 14.1ms | **8.18ms** |
| event_detail p95 | 8.1ms | 6.9ms | **4.60ms** |
| list_events p95 | 1.67ms | 2.31ms | **2.52ms** |
| login p95 | 47.5ms | 51.3ms | **13.17ms** |
| http_req_failed | 0 | 0 / 8,431 | **0 / 8,428** |

checks 100.00% (7,801), booking_created 600, booking_conflict 1. Login is ~4×
faster than the reference machine — the PBKDF2 path is the course's known
CPU-bound divergence (noted since S0), so it is a machine fact, not a change.

**The half Daniel did not answer, and it is the point (ADD to §8):** the baseline
is deliberately frozen **keyless**, so this run measures *the cost of the feature
on traffic that does not use it* — and the cost is **zero**. That is not luck, it
is the placement decision paying a second dividend:

> The key claim lives **inside txn 1, and only when a key is present.** A filter
> or middleware design would have put a lookup in front of **100%** of booking
> traffic — including the keyless storefront. **The same decision that made
> idempotency correct also made it free for everyone who doesn't use it.**

Pay-per-use is a property worth naming out loud: correctness placement and cost
placement were the same choice, and the k6 run is the receipt. Ask Q10's second
half explicitly on camera — the number is boring on purpose, and the reason it is
boring is the lesson.

---

## Station closed

34 tests green · gauntlet 9/9 · baseline clean · registry #3 struck, #4
demonstrated-and-armed, #9 planted. Verdict and defect list → `s4-feedback.md`.

*Station closed 2026-08-07. S5 continues in s5-dryrun.md.*

---

## Appendix — commits A–C, the full write order and the code

Everything below is verbatim from the `s4` tag. The tag is one squashed commit;
this appendix is the three-commit teaching order from `stations/s4.md` §4–§6,
with the write order inside each commit resolved so the code compiles as you go.
NEW files are given in full; EDITED files show only the hunks that change.

Where a file is touched by two commits (`ErrorMapper`, `BookingController`,
`CompositionRoot`), the hunks are split between them and labelled.

---

### Commit A — `auth: partner tokens — machines get credentials of their own`

Write order: schema → hashing → domain → repository → exception → the resolver →
the callers → seed → docs → tests. Each step only depends on the ones above it.

#### A1. `src/main/resources/db/migration/V4__partners.sql` — NEW

The table IS the policy: `token_hash` (never the token), `status` so revocation is
an UPDATE and not a deploy, and `customer_id` so the partner acts through a service
account — bookings need an owner, and every downstream table keeps working unchanged.

```sql
-- Partners: machine consumers of the API with static bearer tokens.
--
-- token_hash is SHA-256 of the token, not PBKDF2 like customer passwords: passwords
-- are low-entropy human secrets that need a deliberately slow hash; API tokens are
-- 256-bit random strings, so a fast hash both suffices and keeps per-request auth
-- cheap. The plaintext token is shown once at creation and never stored.
--
-- Each partner acts through a service-account customer (customer_id): bookings
-- always belong to a customer, so the partner IS a customer of record — one auth
-- model for humans (sessions), one for machines (tokens), one ownership model.

create table partners (
    id          bigint generated always as identity primary key,
    name        text not null unique,
    token_hash  text not null unique,
    status      text not null default 'ACTIVE' check (status in ('ACTIVE', 'DISABLED')),
    customer_id bigint not null references customers (id),
    created_at  timestamptz not null default now()
);
```

#### A2. `src/main/java/com/rockthecode/ticketing/auth/Tokens.java` — NEW

Fast hashing, kept deliberately separate from `Passwords`. Slow hashes defend
low-entropy human secrets; a 256-bit token gains nothing from PBKDF2 and would cost
~50ms on every partner request (gotcha 11). Commit C reuses `sha256Hex` for the
request fingerprint — write it once, here.

```java
package com.rockthecode.ticketing.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Fast hashing for high-entropy secrets and request fingerprints. Deliberately NOT
 * {@link Passwords}: PBKDF2's slowness defends low-entropy human passwords; a
 * 256-bit random API token or a request hash gains nothing from it and would pay
 * ~50ms on every request.
 */
public final class Tokens {

    private Tokens() {}

    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e); // mandated by the JVM spec
        }
    }
}
```

#### A3. `src/main/java/com/rockthecode/ticketing/domain/Partner.java` — NEW

The domain type carries the one behavioural question the resolver asks — `active()`
— so "is this partner allowed in?" is a domain sentence, not a string compare in
the auth layer.

```java
package com.rockthecode.ticketing.domain;

/** A machine consumer of the API. Acts through its service-account customer. */
public record Partner(long id, String name, String status, long customerId) {

    public boolean active() {
        return "ACTIVE".equals(status);
    }
}
```

#### A4. `src/main/java/com/rockthecode/ticketing/repository/PartnerRepository.java` — NEW

SQL only, and lookup is by HASH — the plaintext token never reaches the database.
The `insert` is used by the seed and by the test fixtures.

```java
package com.rockthecode.ticketing.repository;

import com.rockthecode.ticketing.domain.Partner;
import org.jdbi.v3.core.Handle;

import java.util.Optional;

/** SQL only. Lookup is by token HASH — the plaintext token never reaches the database. */
public final class PartnerRepository {

    public Optional<Partner> findByTokenHash(Handle handle, String tokenHash) {
        return handle.createQuery("""
                        select id, name, status, customer_id
                        from partners where token_hash = :hash
                        """)
                .bind("hash", tokenHash)
                .map((rs, ctx) -> new Partner(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("status"),
                        rs.getLong("customer_id")))
                .findOne();
    }

    public long insert(Handle handle, String name, String tokenHash, String status, long customerId) {
        return handle.createQuery("""
                        insert into partners (name, token_hash, status, customer_id)
                        values (:name, :hash, :status, :customerId)
                        returning id
                        """)
                .bind("name", name)
                .bind("hash", tokenHash)
                .bind("status", status)
                .bind("customerId", customerId)
                .mapTo(Long.class)
                .one();
    }
}
```

#### A5. `src/main/java/com/rockthecode/ticketing/auth/ForbiddenException.java` — NEW

401 = "I don't know who you are"; 403 = "I know exactly who you are, and no."
Conflating them costs integrators hours of the wrong investigation.

```java
package com.rockthecode.ticketing.auth;

/**
 * 401 vs 403, kept distinct on purpose: 401 = "I don't know who you are" (bad or
 * missing token); 403 = "I know exactly who you are, and the answer is no"
 * (e.g. a disabled partner). Conflating them costs integrators hours.
 */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
```

#### A6. `src/main/java/com/rockthecode/ticketing/auth/BearerAuth.java` — NEW

One Authorization header, two consumer types. Resolution order matters: the session
map first (no I/O), then one indexed lookup by token hash. Both resolve to a
customer id, so there is exactly one ownership model downstream. Read the class
javadoc on camera — it is the two-models table in prose.

```java
package com.rockthecode.ticketing.auth;

import com.rockthecode.ticketing.domain.Partner;
import com.rockthecode.ticketing.repository.PartnerRepository;
import io.javalin.http.Context;
import org.jdbi.v3.core.Jdbi;

import java.util.Optional;

/**
 * One Authorization header, two consumer types, two auth models — made explicit:
 *
 *   customer session  in-memory token from POST /v1/auth/login; expires with the
 *                     process (a fact with consequences later in the course)
 *   partner token     static credential, SHA-256 hash at rest in the partners
 *                     table; revoked by flipping status, no deploy needed
 *
 * Resolution order: session map first (no I/O), then a single indexed DB lookup
 * for a partner token. Both resolve to a customer id, because a partner acts
 * through its service-account customer — one ownership model downstream.
 */
public final class BearerAuth {

    private final SessionStore sessions;
    private final Jdbi jdbi;
    private final PartnerRepository partners;

    public BearerAuth(SessionStore sessions, Jdbi jdbi, PartnerRepository partners) {
        this.sessions = sessions;
        this.jdbi = jdbi;
        this.partners = partners;
    }

    /** For protected handlers: resolves the Authorization header or throws (401/403). */
    public long requireCustomer(Context ctx) {
        String header = ctx.header("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw new UnauthorizedException("missing bearer token");
        }
        String token = header.substring("Bearer ".length()).trim();

        Optional<Long> session = sessions.customerIdFor(token);
        if (session.isPresent()) {
            return session.get();
        }

        Optional<Partner> partner = jdbi.withHandle(handle ->
                partners.findByTokenHash(handle, Tokens.sha256Hex(token)));
        if (partner.isEmpty()) {
            throw new UnauthorizedException("invalid or expired token");
        }
        if (!partner.get().active()) {
            // 403, not 401: the token is real, the access is revoked — tell them so
            throw new ForbiddenException(
                    "partner '" + partner.get().name() + "' is disabled; contact support");
        }
        return partner.get().customerId();
    }
}
```

#### A7. `src/main/java/com/rockthecode/ticketing/http/ErrorMapper.java` — EDITED (403 only)

The new status gets a name in the catalog. The 422/409 idempotency mappings in the
same method belong to commit C.

```diff
 package com.rockthecode.ticketing.http;

 import com.fasterxml.jackson.annotation.JsonInclude;
+import com.rockthecode.ticketing.auth.ForbiddenException;
 import com.rockthecode.ticketing.auth.UnauthorizedException;
@@
         app.exception(UnauthorizedException.class, (e, ctx) ->
                 respond(ctx, 401, "UNAUTHORIZED", e.getMessage(), null));
+        app.exception(ForbiddenException.class, (e, ctx) ->
+                respond(ctx, 403, "FORBIDDEN", e.getMessage(), null));
```

#### A8. `src/main/java/com/rockthecode/ticketing/http/AuthController.java` — EDITED

`/auth/me` must answer for both consumer types: a partner token resolves to the
partner's service-account customer, so "who am I?" works for machines too.

```diff
@@
 import com.rockthecode.ticketing.auth.Passwords;
+import com.rockthecode.ticketing.auth.BearerAuth;
 import com.rockthecode.ticketing.auth.SessionStore;
@@
     private final SessionStore sessions;
+    private final BearerAuth auth;
     private final ObjectMapper objectMapper;

     public AuthController(Jdbi jdbi, CustomerRepository customers, SessionStore sessions,
-                          ObjectMapper objectMapper) {
+                          BearerAuth auth, ObjectMapper objectMapper) {
         this.jdbi = jdbi;
         this.customers = customers;
         this.sessions = sessions;
+        this.auth = auth;
         this.objectMapper = objectMapper;
     }
@@
     public void me(Context ctx) {
-        long customerId = sessions.requireCustomer(ctx);
+        // BearerAuth, not sessions directly: a partner token answers "who am I?"
+        // too — it resolves to the partner's service-account customer
+        long customerId = auth.requireCustomer(ctx);
```

#### A9. `src/main/java/com/rockthecode/ticketing/http/BookingController.java` — EDITED (auth swap ONLY)

The write endpoints stop reaching into `SessionStore` and go through `BearerAuth`.
The idempotency-key handling in this same file is commit C (step C9) — leave
`create(...)` returning the confirmation as it does today.

```diff
@@
-import com.rockthecode.ticketing.auth.SessionStore;
+import com.rockthecode.ticketing.auth.BearerAuth;
@@
     private final BookingService bookings;
-    private final SessionStore sessions;
+    private final BearerAuth auth;
     private final ObjectMapper objectMapper;

-    public BookingController(BookingService bookings, SessionStore sessions, ObjectMapper objectMapper) {
+    public BookingController(BookingService bookings, BearerAuth auth, ObjectMapper objectMapper) {
         this.bookings = bookings;
-        this.sessions = sessions;
+        this.auth = auth;
         this.objectMapper = objectMapper;
     }

     public void create(Context ctx) {
-        long customerId = sessions.requireCustomer(ctx);
+        long customerId = auth.requireCustomer(ctx);
@@
     public void myBookings(Context ctx) {
-        long customerId = sessions.requireCustomer(ctx);
+        long customerId = auth.requireCustomer(ctx);
         ctx.json(bookings.bookingsForCustomer(customerId));
     }
```

#### A10. `src/main/java/com/rockthecode/ticketing/bootstrap/CompositionRoot.java` — EDITED (auth wiring ONLY)

One `BearerAuth`, built once, handed to both controllers. The idempotency-store
selection and the `BookingService` constructor change are commit C (step C7).

```diff
@@
+import com.rockthecode.ticketing.auth.BearerAuth;
 import com.rockthecode.ticketing.auth.SessionStore;
@@
+import com.rockthecode.ticketing.repository.PartnerRepository;
@@
         OrganizerRepository organizerRepository = new OrganizerRepository();
+        PartnerRepository partnerRepository = new PartnerRepository();
+
+        // one Authorization header, two auth models: sessions for humans, tokens for partners
+        BearerAuth bearerAuth = new BearerAuth(sessionStore, jdbi, partnerRepository);
@@
         AuthController authController =
-                new AuthController(jdbi, customerRepository, sessionStore, objectMapper);
+                new AuthController(jdbi, customerRepository, sessionStore, bearerAuth, objectMapper);
         EventController eventController = new EventController(eventService);
         BookingController bookingController =
-                new BookingController(bookingService, sessionStore, objectMapper);
+                new BookingController(bookingService, bearerAuth, objectMapper);
```

#### A11. `src/main/java/com/rockthecode/ticketing/seed/SeedMain.java` — EDITED

Two partners, one ACTIVE and one DISABLED, with fixed demo tokens printed by the
seed — the labs and the recording use them verbatim. In production a token is
generated once, shown once, and only its hash is kept.

```diff
@@
 import com.rockthecode.ticketing.auth.Passwords;
+import com.rockthecode.ticketing.auth.Tokens;
 import com.rockthecode.ticketing.config.AppConfig;
+import com.rockthecode.ticketing.repository.PartnerRepository;
@@
     public static final String DEMO_PASSWORD = "demo";

+    // Demo partner tokens — fixed so labs and recordings can use them verbatim.
+    // In production a token is generated once, shown once, and only its hash is kept.
+    public static final String PARTNER_TOKEN = "tk_live_tickethub_c8f2a9d4e61b7305";
+    public static final String DISABLED_PARTNER_TOKEN = "tk_live_retired_partner_00000000";
+
@@
         System.out.printf("  %d customers created (password for all: %s; try %s)%n",
                 customerIds.size(), DEMO_PASSWORD, DEMO_EMAIL);
+        jdbi.useHandle(SeedMain::insertPartners);
+        System.out.printf("  2 partners created (ACTIVE token: %s; DISABLED token: %s)%n",
+                PARTNER_TOKEN, DISABLED_PARTNER_TOKEN);
@@
+    /** Each partner acts through a service-account customer; only token HASHES are stored. */
+    private static void insertPartners(Handle h) {
+        long hubCustomer = h.createQuery(
+                        "insert into customers (email, full_name, password_hash) values (:e, :n, :p) returning id")
+                .bind("e", "service+tickethub@example.com")
+                .bind("n", "TicketHub (service account)")
+                .bind("p", Passwords.hash(DEMO_PASSWORD))
+                .mapTo(Long.class).one();
+        long retiredCustomer = h.createQuery(
+                        "insert into customers (email, full_name, password_hash) values (:e, :n, :p) returning id")
+                .bind("e", "service+retired@example.com")
+                .bind("n", "Retired Partner (service account)")
+                .bind("p", Passwords.hash(DEMO_PASSWORD))
+                .mapTo(Long.class).one();
+        new PartnerRepository().insert(h, "TicketHub", Tokens.sha256Hex(PARTNER_TOKEN), "ACTIVE", hubCustomer);
+        new PartnerRepository().insert(h, "Retired Partner", Tokens.sha256Hex(DISABLED_PARTNER_TOKEN),
+                "DISABLED", retiredCustomer);
+    }
+
```

#### A12. `docs/security.md` — NEW

The threat-model checklist. Read the "what we defer" half on camera: deliberate
deferral is the senior move; silence reads as an oversight.

```markdown
# Security notes — the partner integration surface

A threat-model checklist for the auth introduced at S4: what we protect against,
how, and what we consciously defer. Honest deferrals are listed because an
unexplained absence reads as an oversight; these are decisions.

## Two consumer types, two auth models

| | Customers (humans) | Partners (machines) |
|---|---|---|
| Credential | email + password | static bearer token (`tk_live_…`) |
| At rest | **PBKDF2**, 100k iterations, per-user salt | **SHA-256** of the token |
| Why that hash | passwords are low-entropy; the hash must be *slow* to brute-force | tokens are 256-bit random; slow hashing adds cost, not safety |
| Lifetime | in-memory session, dies with the process | until the row is deleted or `status` flips |
| Revocation | restart (crude — a known limitation) | `update partners set status='DISABLED'` — takes effect on the next request, no deploy |
| Identity downstream | customer id | the partner's service-account customer id |

## What we do

- [x] **No plaintext credentials at rest.** Passwords are PBKDF2; partner tokens are
  stored as SHA-256 and shown exactly once at creation. A database dump does not
  yield working credentials.
- [x] **No credentials in logs.** Log lines carry customer/partner *ids*, never
  tokens or passwords. (Grep discipline: `Authorization` appears nowhere in a log
  statement.)
- [x] **401 vs 403 distinguished.** 401 = unknown credential; 403 = known and
  refused (disabled partner). Integrators debugging at 2am get the truth.
- [x] **Uniform login errors.** Unknown email and wrong password return the same
  401 — the login endpoint doesn't confirm which emails have accounts.
- [x] **Constant-time password comparison** (in `Passwords`); token lookup is by
  hash equality in an index, which does not compare user input against a stored
  secret byte-by-byte.
- [x] **Revocation without deploy** for partners (the `status` column).

## What we defer, and to where

- [ ] **TLS** — assumed terminated upstream (a load balancer arrives at S8; until
  then, lab traffic is localhost).
- [ ] **Rate limiting / lockout** — a wrong token today costs us one indexed SELECT;
  a determined guesser is S8's load-shedding conversation. Token entropy (256 bits)
  makes online guessing impractical regardless.
- [ ] **Scopes / permissions** — every partner can do everything a customer can.
  The first partner-only or admin-only endpoint forces a roles model; not invented
  before it's needed.
- [ ] **Token rotation ceremony** — supported mechanically (insert new row, delete
  old), but no overlapping-validity workflow or expiry. Documented, not built.
- [ ] **Session hardening** — customer sessions have no expiry, no refresh, and live
  in process memory. This is a *planted* course debt with its own stations; do not
  fix it here.
- [ ] **Secrets management** — the demo seed prints fixed tokens for reproducibility.
  Real provisioning generates them and shows them once.
```

#### A13. `src/test/java/com/rockthecode/ticketing/Fixtures.java` — EDITED

A partner fixture that mints the service-account customer and the hashed token in
one call, plus the new tables in `truncateAll`. Note: `idempotency_keys` in the
truncate list is commit C's table — if you commit strictly in order, add that word
when you write `V5`; everything else here is commit A.

```diff
@@
 import com.rockthecode.ticketing.auth.Passwords;
+import com.rockthecode.ticketing.auth.Tokens;
+import com.rockthecode.ticketing.repository.PartnerRepository;
@@
     public static void truncateAll(Jdbi jdbi) {
         jdbi.useHandle(h -> h.execute("""
-                truncate payments, standing_tickets, booking_seats, bookings, customers,
-                         seats, sections, venue_seats, venue_rows, venue_sections, venues,
-                         pricing_tiers, events, organizers
+                truncate idempotency_keys, partners, payments, standing_tickets, booking_seats,
+                         bookings, customers, seats, sections, venue_seats, venue_rows,
+                         venue_sections, venues, pricing_tiers, events, organizers
                 restart identity cascade"""));
     }

+    /** A partner with a service-account customer; returns the service customer id. */
+    public static long partner(Jdbi jdbi, String name, String token, String status) {
+        return jdbi.withHandle(h -> {
+            long customerId = h.createQuery(
+                            "insert into customers (email, full_name, password_hash) values (:email, :name, :hash) returning id")
+                    .bind("email", "service+" + name.toLowerCase() + "@test.com")
+                    .bind("name", name + " (service account)")
+                    .bind("hash", PASSWORD_HASH)
+                    .mapTo(Long.class).one();
+            new PartnerRepository().insert(h, name, Tokens.sha256Hex(token), status, customerId);
+            return customerId;
+        });
+    }
+
```

#### A14. `src/test/java/com/rockthecode/ticketing/PartnerAuthIT.java` — NEW

Four tests pin the whole commit: booking ownership through the service account,
403-not-401 for a disabled partner, 401 for an unknown token, and `/auth/me` for a
machine caller.

```java
package com.rockthecode.ticketing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The second consumer type, pinned: partner tokens authenticate machine callers,
 * resolve to the partner's service-account customer, and are revocable via the
 * status column — with 401 (unknown) and 403 (known, refused) kept distinct.
 */
class PartnerAuthIT {

    static CompositionRoot root;
    static Javalin server;
    static HttpClient http;
    static ObjectMapper json;
    static String baseUrl;

    @BeforeAll
    static void start() {
        root = CompositionRoot.create(TestDatabase.config(TestPaymentSim.baseUrl()));
        server = App.buildServer(root);
        server.start(0);
        baseUrl = "http://localhost:" + server.port();
        http = HttpClient.newHttpClient();
        json = new ObjectMapper();
    }

    @AfterAll
    static void stop() {
        server.stop();
        root.close();
    }

    @BeforeEach
    void cleanDatabase() {
        Fixtures.truncateAll(root.jdbi());
    }

    @Test
    void aPartnerTokenBooksThroughItsServiceAccount() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long serviceCustomerId = Fixtures.partner(root.jdbi(), "TestHub", "tk_test_valid_0123456789", "ACTIVE");

        HttpResponse<String> response = book(event.eventId(), event.seatIds().get(0), "tk_test_valid_0123456789");
        assertEquals(201, response.statusCode());

        root.jdbi().useHandle(h -> assertEquals(serviceCustomerId,
                h.createQuery("select customer_id from bookings order by id desc limit 1")
                        .mapTo(Long.class).one(),
                "the booking belongs to the partner's service account"));
    }

    @Test
    void aDisabledPartnerIsForbiddenNotUnauthorized() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        Fixtures.partner(root.jdbi(), "OldHub", "tk_test_disabled_0123456", "DISABLED");

        HttpResponse<String> response = book(event.eventId(), event.seatIds().get(0), "tk_test_disabled_0123456");
        assertEquals(403, response.statusCode(), "we KNOW this token — the answer is no, not who-are-you");
        assertEquals("FORBIDDEN", json.readTree(response.body()).get("code").asText());
    }

    @Test
    void anUnknownTokenIs401() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        HttpResponse<String> response = book(event.eventId(), event.seatIds().get(0), "tk_test_never_issued_000");
        assertEquals(401, response.statusCode());
        assertEquals("UNAUTHORIZED", json.readTree(response.body()).get("code").asText());
    }

    @Test
    void aPartnerTokenAnswersAuthMe() throws Exception {
        Fixtures.partner(root.jdbi(), "WhoAmI", "tk_test_whoami_012345678", "ACTIVE");
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/auth/me"))
                .header("Authorization", "Bearer tk_test_whoami_012345678")
                .GET().build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals("WhoAmI (service account)", json.readTree(response.body()).get("fullName").asText());
    }

    private HttpResponse<String> book(long eventId, long seatId, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/v1/events/" + eventId + "/bookings"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString("{\"seatIds\": [" + seatId + "]}"))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
```

---

### Commit B — `labs: the partner grows a timeout and a retry`

No production code changes here: the break already exists on `s3`. This commit only
builds the instrument that makes it visible and repeatable.

#### B1. `payment-sim/src/main/java/com/rockthecode/paymentsim/PaymentSim.java` — EDITED

A runtime control panel for latency and decline rate — the way a real gateway's
test-mode dashboard works. No container restart between takes.

```diff
@@
         app.get("/health", ctx -> ctx.json(Map.of("status", "up")));

+        // Lab control panel: flip the knobs at runtime without restarting the
+        // container — the way a real gateway's test-mode dashboard would.
+        app.post("/admin/knobs", ctx -> {
+            JsonNode body = json.readTree(ctx.body());
+            if (body.hasNonNull("latencyMs")) {
+                this.latencyMs = body.get("latencyMs").asLong();
+            }
+            if (body.hasNonNull("declineRate")) {
+                this.declineRate = body.get("declineRate").asDouble();
+            }
+            log.info("knobs set: latencyMs={}, declineRate={}", this.latencyMs, this.declineRate);
+            ctx.json(Map.of("latencyMs", this.latencyMs, "declineRate", this.declineRate));
+        });
+
         app.post("/charge", ctx -> {
```

#### B2. `labs/partner-sim/partner-sim.mjs` — EDITED

The partner grows a production HTTP client: `CLIENT_TIMEOUT_MS` (AbortSignal),
`RETRIES` (the same intent again), `STANDING=1`, `IDEMPOTENCY=0/1`, `PARTNER_TOKEN`.
**Point at the retry loop on camera: `const key = IDEMPOTENCY ? randomUUID() : null;`
sits OUTSIDE the loop — the key is generated per *intent*, not per request. That one
line carries the whole chapter.** Two other beats live in this diff: the response is
read as raw text (`res.text()`) so the replay audit can compare *bytes*, and the
event picker now keeps searching until it finds standing room (gotcha 9).

```diff
@@
+// S4 knobs (the partner's client policy):
+//   PARTNER_TOKEN=tk_live_...   authenticate with a static partner token (no login)
+//   STANDING=1                  book 2 standing tickets instead of a seat
+//   CLIENT_TIMEOUT_MS=500       abort the booking call after this long
+//   RETRIES=1                   retry the SAME intent after a timeout
+//   IDEMPOTENCY=0               do NOT send an Idempotency-Key (the S4 break)
+//
@@
+import { randomUUID } from 'node:crypto';
+
 const BASE_URL = process.env.BASE_URL || 'http://localhost:8080';
@@
 const BOOK = process.env.BOOK !== '0';
+// S4 knobs — the partner's client policy:
+const PARTNER_TOKEN = process.env.PARTNER_TOKEN || null;      // static token instead of a login
+const BOOK_STANDING = process.env.STANDING === '1';           // book standing tickets instead of a seat
+const CLIENT_TIMEOUT_MS = Number(process.env.CLIENT_TIMEOUT_MS || 0);  // 0 = no client timeout
+const RETRIES = Number(process.env.RETRIES || 0);             // retries after a timeout
+const IDEMPOTENCY = process.env.IDEMPOTENCY !== '0';          // send an Idempotency-Key per intent
@@ ---------- api client ----------
-async function call(method, path, { token, body, expect = [200] } = {}) {
-  const headers = { 'Content-Type': 'application/json' };
+async function call(method, path, { token, body, expect = [200], headers: extra = {}, timeoutMs = 0 } = {}) {
+  const headers = { 'Content-Type': 'application/json', ...extra };
   if (token) headers.Authorization = `Bearer ${token}`;
-  const res = await fetch(API + path, { method, headers, body: body ? JSON.stringify(body) : undefined });
-  const json = await res.json().catch(() => fail(`${method} ${path}`, 'a JSON body', `HTTP ${res.status}, unparseable body`));
+  const res = await fetch(API + path, {
+    method, headers,
+    body: body ? JSON.stringify(body) : undefined,
+    signal: timeoutMs > 0 ? AbortSignal.timeout(timeoutMs) : undefined,
+  });
+  const raw = await res.text();
+  const json = raw ? JSON.parse(raw) : fail(`${method} ${path}`, 'a JSON body', `HTTP ${res.status}, empty body`);
   if (!expect.includes(res.status)) {
     console.error(`\nUNEXPECTED STATUS on ${method} ${path}: ${res.status} (wanted ${expect})`);
-    console.error(`  body: ${JSON.stringify(json)?.slice(0, 300)}`);
+    console.error(`  body: ${raw?.slice(0, 300)}`);
     process.exit(1);
   }
   if (res.status >= 400) assertShape(json, ERROR, `${method} ${path} error body`);
-  return { status: res.status, json };
+  return { status: res.status, json, raw, headers: res.headers };
 }
@@
-// 2. detail + availability on one event
-const target = onSale[Math.floor(Math.random() * onSale.length)];
-const { json: detail } = await call('GET', `/events/${target.id}`);
-assertShape(detail, EVENT_DETAIL, 'detail');
-
-const { json: availability } = await call('GET', `/events/${target.id}/availability`);
-assertShape(availability, AVAILABILITY, 'availability');
-for (const section of availability.sections) {
-  if (section.kind === 'STANDING') assertShape(section.standing, STANDING, `availability.section[${section.id}].standing`);
+// 2. detail + availability on one event (when booking standing, find one with room)
+const shuffled = [...onSale].sort(() => Math.random() - 0.5);
+let target = null;
+let detail = null;
+let availability = null;
+for (const candidate of shuffled) {
+  const detailRes = await call('GET', `/events/${candidate.id}`);
+  assertShape(detailRes.json, EVENT_DETAIL, 'detail');
+  const availRes = await call('GET', `/events/${candidate.id}/availability`);
+  assertShape(availRes.json, AVAILABILITY, 'availability');
+  for (const section of availRes.json.sections) {
+    if (section.kind === 'STANDING') assertShape(section.standing, STANDING, `availability.section[${section.id}].standing`);
+  }
+  target = candidate; detail = detailRes.json; availability = availRes.json;
+  if (!BOOK_STANDING || availability.sections.some((s) => s.kind === 'STANDING' && s.standing.remaining >= 2)) break;
 }
 console.log(`  event ${target.id} "${target.name}": ${availability.availableCapacity}/${availability.totalCapacity} available`);

 if (BOOK) {
-  // 3. log in and book one seat, asserting the money matches the published tier price
-  const { json: login } = await call('POST', '/auth/login', { body: { email: EMAIL, password: PASSWORD } });
-  assertShape(login, LOGIN, 'login');
+  // 3. authenticate — a static partner token (machines) or a customer login (humans)
+  let token = PARTNER_TOKEN;
+  if (token) {
+    console.log('  authenticated as a partner (static token)');
+  } else {
+    const { json: login } = await call('POST', '/auth/login', { body: { email: EMAIL, password: PASSWORD } });
+    assertShape(login, LOGIN, 'login');
+    token = login.token;
+  }

+  // the intent: 2 standing tickets (STANDING=1) or one seat, price checked either way
   const tierPrice = Object.fromEntries(detail.pricingTiers.map((t) => [t.id, t.priceMinorUnits]));
-  const seats = availability.sections
-      .filter((s) => s.kind === 'SEATED')
-      .flatMap((s) => s.rows.flatMap((r) => r.seats))
-      .filter((s) => s.status === 'AVAILABLE');
-  if (seats.length === 0) { console.log('  target sold out; skipping booking'); }
-  else {
-    let booked = false;
-    for (let attempt = 0; attempt < 3 && !booked; attempt++) {
+  let payload = null;
+  let expectedTotal = null;
+  if (BOOK_STANDING) {
+    const section = availability.sections.find((s) => s.kind === 'STANDING' && s.standing.remaining >= 2);
+    if (section) {
+      payload = { standing: [{ sectionId: section.id, quantity: 2 }] };
+      expectedTotal = 2 * section.standing.priceMinorUnits;
+    } else { console.log('  no standing room at this event; skipping booking'); }
+  } else {
+    const seats = availability.sections
+        .filter((s) => s.kind === 'SEATED')
+        .flatMap((s) => s.rows.flatMap((r) => r.seats))
+        .filter((s) => s.status === 'AVAILABLE');
+    if (seats.length > 0) {
       const seat = seats[Math.floor(Math.random() * seats.length)];
-      const { status, json } = await call('POST', `/events/${target.id}/bookings`,
-          { token: login.token, body: { seatIds: [seat.id] }, expect: [201, 409] });
-      if (status === 409) { console.log(`  409 ${json.code} (lost the race) — retrying another seat`); continue; }
-      assertShape(json, CONFIRMATION, 'confirmation');
-      if (json.totalMinorUnits !== tierPrice[seat.pricingTierId]) {
-        fail('confirmation.totalMinorUnits', `the published tier price ${tierPrice[seat.pricingTierId]}`, json.totalMinorUnits);
+      payload = { seatIds: [seat.id] };
+      expectedTotal = tierPrice[seat.pricingTierId];
+    } else { console.log('  target sold out; skipping booking'); }
+  }
+
+  if (payload) {
+    // ONE intent, however many attempts: the key is generated per intent, not per
+    // request — that is the entire idempotency contract from the client side
+    const key = IDEMPOTENCY ? randomUUID() : null;
+    const headers = key ? { 'Idempotency-Key': key } : {};
+
+    let confirmation = null;
+    let confirmationRaw = null;
+    for (let attempt = 0; attempt <= RETRIES && !confirmation; attempt++) {
+      try {
+        const { status, json, raw } = await call('POST', `/events/${target.id}/bookings`,
+            { token, body: payload, headers, timeoutMs: CLIENT_TIMEOUT_MS, expect: [201, 409] });
+        if (status === 409) { console.log(`  409 ${json.code} — giving up on this intent`); break; }
+        confirmation = json;
+        confirmationRaw = raw;
+        console.log(`  attempt ${attempt + 1}: 201 — booking #${json.bookingId}`);
+      } catch (e) {
+        if (e.name === 'TimeoutError' || e.name === 'AbortError') {
+          console.log(`  attempt ${attempt + 1}: TIMED OUT after ${CLIENT_TIMEOUT_MS}ms`
+              + (attempt < RETRIES ? ' — retrying the SAME intent' : ' — out of retries'));
+          continue;
+        }
+        throw e;
       }
-      console.log(`  booked seat ${seat.id} on booking #${json.bookingId} for ${json.totalMinorUnits} minor units`);
-      booked = true;
     }

-    // 4. the booking shows up under /me/bookings
-    const { json: mine } = await call('GET', '/me/bookings', { token: login.token });
-    assertShape(mine, [MY_BOOKING], 'myBookings');
-    console.log(`  /me/bookings lists ${mine.length} booking(s)`);
+    if (confirmation) {
+      assertShape(confirmation, CONFIRMATION, 'confirmation');
+      if (expectedTotal !== null && confirmation.totalMinorUnits !== expectedTotal) {
+        fail('confirmation.totalMinorUnits', `the published price ${expectedTotal}`, confirmation.totalMinorUnits);
+      }
+      console.log(`  booked #${confirmation.bookingId} for ${confirmation.totalMinorUnits} minor units${key ? ' (keyed)' : ''}`);
+
+      if (key) {
+        // replay audit: the same key + same body must return the SAME BYTES, marked
+        // as a replay — and must not create a second booking or a second charge
+        const replay = await call('POST', `/events/${target.id}/bookings`,
+            { token, body: payload, headers, expect: [201] });
+        if (replay.headers.get('idempotency-replayed') !== 'true') {
+          fail('replay headers', 'Idempotency-Replayed: true', 'header missing');
+        }
+        if (replay.raw !== confirmationRaw) {
+          fail('replay body', 'byte-identical to the original response', replay.raw?.slice(0, 200));
+        }
+        checksRun += 2;
+        console.log('  replay audit: byte-identical response, no second booking, no second charge');
+      }
+
+      // 4. the booking shows up under /me/bookings
+      const { json: mine } = await call('GET', '/me/bookings', { token });
+      assertShape(mine, [MY_BOOKING], 'myBookings');
+      console.log(`  /me/bookings lists ${mine.length} booking(s)`);
+    }
   }
 }
```

> The replay-audit block runs only when `IDEMPOTENCY` is on, so it is inert until
> commit C ships the server side. Write it now anyway — it is the assertion that
> proves the fix, and it must not be authored after seeing the result.

#### B3. `labs/s4/slow_gateway.sh` — NEW

`chmod +x` it. One argument, no argument resets to the pinned 100ms.

```bash
#!/usr/bin/env bash
# Turn the payment gateway's latency knob at runtime (the sim's test-mode dashboard).
#
#   ./labs/s4/slow_gateway.sh 1500    # charges now take 1.5s
#   ./labs/s4/slow_gateway.sh         # back to the pinned 100ms
set -euo pipefail
LATENCY=${1:-100}
curl -s -X POST "${GATEWAY_URL:-http://localhost:9090}/admin/knobs" \
  -H 'Content-Type: application/json' \
  -d "{\"latencyMs\": $LATENCY}"
echo
```

#### B4. `labs/s4/double_charge.sql` — NEW

Three evidence queries: the partner money trail, the smoking-gun pair join, and the
PENDING-with-no-payment-row scan (that third one is for §7's unheard charge). The
`between interval '0 seconds' and interval '10 seconds'` plus the one-hour recency
filter are load-bearing — see gotcha 7.

```sql
-- S4 evidence queries. Run after the retry break:
--   docker compose exec -T postgres psql -U ticketing -d ticketing -f - < labs/s4/double_charge.sql

-- 1) THE MONEY TRAIL for partner traffic: every booking made through a partner's
--    service account, with its charges. After the break you will see one INTENT
--    as two CONFIRMED bookings, each with its own SUCCEEDED charge.
select b.id as booking_id, pt.name as partner, b.status,
       b.total_minor_units, p.status as payment, b.created_at
from bookings b
join partners pt on pt.customer_id = b.customer_id
left join payments p on p.booking_id = b.id
order by b.id desc
limit 10;

-- 2) THE SMOKING GUN: pairs of bookings that are the same intent executed twice —
--    same customer, same event, same amount, created within 10 seconds, both
--    successfully charged. A healthy system returns zero rows.
select b1.id as first_booking, b2.id as second_booking,
       b1.customer_id, b1.event_id, b1.total_minor_units as charged_each,
       2 * b1.total_minor_units as customer_paid_total,
       b2.created_at - b1.created_at as gap
from bookings b1
join bookings b2
  on b2.customer_id = b1.customer_id
 and b2.event_id = b1.event_id
 and b2.total_minor_units = b1.total_minor_units
 and b2.id > b1.id
 and b2.created_at - b1.created_at between interval '0 seconds' and interval '10 seconds'
where b1.created_at > now() - interval '1 hour'   -- the break you just caused, not seed noise
  and exists (select 1 from payments where booking_id = b1.id and status = 'SUCCEEDED')
  and exists (select 1 from payments where booking_id = b2.id and status = 'SUCCEEDED')
order by b1.id desc;

-- 3) THE UNHEARD CHARGE (registry #4): bookings stuck PENDING with NO payment row
--    on our side. If the gateway's log says SUCCEEDED for their reference, money
--    moved and only the gateway knows. (Fix: reconciliation — a later station.)
select b.id as booking_id, b.status, b.total_minor_units, b.created_at
from bookings b
where b.status = 'PENDING'
  and not exists (select 1 from payments where booking_id = b.id)
order by b.id desc
limit 10;
```

#### B5. `labs/s4/README.md` — NEW

The lab script itself; its sequence diagram is the slide for §2. Written last so the
commands it documents already exist.

````markdown
# S4 lab — the retry that charges twice

A client timeout is not a failure signal — it's an *unknown outcome* signal. The
server keeps working after the client hangs up. A client that treats "timed out" as
"didn't happen" and retries will execute the intent twice; when the intent moves
money, that's a double charge.

```mermaid
sequenceDiagram
    participant P as Partner client (500ms timeout)
    participant A as App
    participant G as Gateway (1500ms)
    P->>A: POST bookings (attempt 1)
    Note over P: 500ms... ABORT — "must have failed"
    P->>A: POST bookings (attempt 2, same intent)
    A->>G: charge #1 (still running!)
    A->>G: charge #2
    G-->>A: SUCCEEDED
    G-->>A: SUCCEEDED
    Note over P: partner saw 2 timeouts — believes NOTHING was booked
    Note over A: 2 CONFIRMED bookings, 2 charges — customer paid twice
```

## The break (works on any build — the client just doesn't send keys)

```bash
./labs/s4/slow_gateway.sh 1500      # the gateway has a bad day

PARTNER_TOKEN=tk_live_tickethub_c8f2a9d4e61b7305 STANDING=1 \
CLIENT_TIMEOUT_MS=500 RETRIES=1 IDEMPOTENCY=0 \
node labs/partner-sim/partner-sim.mjs
# -> attempt 1: TIMED OUT ... attempt 2: TIMED OUT ... (partner believes: nothing happened)

sleep 4
docker compose exec -T postgres psql -U ticketing -d ticketing -f - < labs/s4/double_charge.sql
# recorded on this machine: bookings 4558+4559, both CONFIRMED, both SUCCEEDED,
# 497ms apart — the customer paid 45,600 for a 22,800 intent and holds 4 tickets
```

## The fix, felt (same scenario, keys on)

```bash
PARTNER_TOKEN=tk_live_tickethub_c8f2a9d4e61b7305 STANDING=1 \
CLIENT_TIMEOUT_MS=600 RETRIES=3 \
node labs/partner-sim/partner-sim.mjs
# recorded: attempts 1-2 time out, attempt 3 -> 201 for the ORIGINAL booking,
# replay audit: byte-identical response, one booking, one charge
```

## The uglier sibling: the unheard charge (registry #4 — demo only, fix is a later station)

Make the gateway slower than OUR server-side timeout (`payment.timeout-ms` = 2000):

```bash
./labs/s4/slow_gateway.sh 3000
# book once with a key -> 502 PAYMENT_UNAVAILABLE, booking PENDING
# retry the same key    -> 409 IDEMPOTENCY_KEY_IN_FLIGHT (honest uncertainty)
docker compose logs payment-sim | tail -2
# gateway log: charge ... reference=booking-4561 -> SUCCEEDED   <- money moved
# our DB:     booking 4561 PENDING, zero payment rows           <- we don't know
./labs/s4/slow_gateway.sh 100
```

Idempotency keys turned "charged twice" into "honestly unresolved". Resolving the
unresolved — reconciliation — is deferred work, and deferred work is the next
station's whole subject.

Reset the knob (`./labs/s4/slow_gateway.sh`) before running anything else.
````

**Run the break now, on camera** (§2). This is the felt centre of the chapter, and
it must be recorded before any of commit C exists.

---

### Commit C — `booking: idempotency keys — one intent, at most one execution`

Write order: schema → the store abstraction and its two implementations → the two
new exceptions → config → the service (the heart) → wiring → the controller → the
error catalog → docs → tests → gauntlet. `BookingService` must exist before
`CompositionRoot` compiles, so it comes first among the two.

#### C1. `src/main/resources/db/migration/V5__idempotency_keys.sql` — NEW

Read the header comment aloud. Two deliberate choices: `response_body` is **TEXT,
not jsonb**, because replays must be byte-identical and jsonb normalizes key order
and whitespace on write (gotcha 1); and there is no expiry column — key GC is
honest future work.

```sql
-- Idempotency keys: one row per booking INTENT. The key is claimed inside the
-- booking's claim transaction (first statement), so "exactly one execution per key"
-- rides on the same unique-index mechanics that guarantee "one seat, one owner".
--
-- Lifecycle:
--   claimed (status_code null)  the intent is executing; concurrent duplicates wait
--   completed (201 + body)      the stored response is replayed verbatim to retries
--   released (row deleted)      the attempt terminally failed with no money moved
--                               (payment declined, claim rolled back) — the key is
--                               free again, a retry is a fresh attempt
--
-- response_body is TEXT, not jsonb, on purpose: replays must be byte-identical to
-- the original response, and jsonb normalizes key order and whitespace on write.

create table idempotency_keys (
    key           text primary key,
    customer_id   bigint not null references customers (id),
    request_hash  text not null,
    status_code   integer,
    response_body text,
    booking_id    bigint references bookings (id),
    created_at    timestamptz not null default now()
);
```

#### C2. `src/main/java/com/rockthecode/ticketing/idempotency/IdempotencyStore.java` — NEW

The interface. Read the javadoc on the `Handle` parameters: the db implementation
joins the service's transactions, the memory implementation ignores them — "an
asymmetry with consequences the course collects later."

```java
package com.rockthecode.ticketing.idempotency;

import org.jdbi.v3.core.Handle;

import java.util.Optional;

/**
 * Where "has this intent already run?" is remembered. Two implementations behind
 * the {@code idempotency.store} config flag:
 *
 *   db      the idempotency_keys table — claims join the booking transaction and
 *           survive restarts (default)
 *   memory  a map in this process — same single-instance semantics, zero schema
 *
 * The {@link Handle} parameters let the db implementation participate in the
 * service-owned transactions; the memory implementation ignores them — an
 * asymmetry with consequences the course collects later.
 */
public interface IdempotencyStore {

    /** One committed attempt's state: in flight while statusCode is null. */
    record Record(String requestHash, Integer statusCode, String responseBody, Long bookingId) {
        public boolean completed() {
            return statusCode != null;
        }
    }

    /**
     * Claim the key for this request, as part of the caller's claim transaction.
     * True = claimed, caller executes the intent. False = the key already exists
     * (a completed response, an in-flight duplicate, or a reused key — the caller
     * reads {@link #find} to tell which).
     */
    boolean tryClaim(Handle handle, String key, long customerId, String requestHash);

    /** The key's current committed state, if any. */
    Optional<Record> find(Handle handle, String key);

    /** The intent completed: store the response to replay to every retry, verbatim. */
    void storeResponse(Handle handle, String key, int statusCode, String responseBody, long bookingId);

    /**
     * The attempt terminally failed with no money moved — free the key so a retry
     * is a fresh attempt. For the db store a rolled-back claim releases itself;
     * the memory store must be released EXPLICITLY on every failure path, because
     * a map does not participate in transactions.
     */
    void release(Handle handle, String key);
}
```

#### C3. `src/main/java/com/rockthecode/ticketing/idempotency/DbIdempotencyStore.java` — NEW

`INSERT .. ON CONFLICT DO NOTHING` buys three properties in one statement: an atomic
winner, concurrent duplicates that *wait* on the in-flight insert, and release-on-
rollback for free. **This is S2's unique index, promoted from seats to intents —
same mechanism, new invariant.** Say exactly that.

```java
package com.rockthecode.ticketing.idempotency;

import org.jdbi.v3.core.Handle;

import java.util.Optional;

/**
 * The durable store. tryClaim is a plain INSERT .. ON CONFLICT DO NOTHING, which
 * buys three properties at once:
 *
 *   1. atomic claim — the unique index picks exactly one winner, same mechanism
 *      as the seat double-sell fix;
 *   2. concurrent duplicates WAIT — a second insert of the same key blocks until
 *      the winner's transaction commits or rolls back, then sees the truth;
 *   3. transactional release — the claim is the first statement of the booking's
 *      claim transaction, so a rolled-back claim frees the key for free.
 */
public final class DbIdempotencyStore implements IdempotencyStore {

    @Override
    public boolean tryClaim(Handle handle, String key, long customerId, String requestHash) {
        int inserted = handle.createUpdate("""
                        insert into idempotency_keys (key, customer_id, request_hash)
                        values (:key, :customerId, :requestHash)
                        on conflict (key) do nothing
                        """)
                .bind("key", key)
                .bind("customerId", customerId)
                .bind("requestHash", requestHash)
                .execute();
        return inserted == 1;
    }

    @Override
    public Optional<Record> find(Handle handle, String key) {
        return handle.createQuery("""
                        select request_hash, status_code, response_body, booking_id
                        from idempotency_keys where key = :key
                        """)
                .bind("key", key)
                .map((rs, ctx) -> new Record(
                        rs.getString("request_hash"),
                        rs.getObject("status_code", Integer.class),
                        rs.getString("response_body"),
                        rs.getObject("booking_id", Long.class)))
                .findOne();
    }

    @Override
    public void storeResponse(Handle handle, String key, int statusCode, String responseBody, long bookingId) {
        handle.createUpdate("""
                        update idempotency_keys
                        set status_code = :status, response_body = :body, booking_id = :bookingId
                        where key = :key
                        """)
                .bind("status", statusCode)
                .bind("body", responseBody)
                .bind("bookingId", bookingId)
                .bind("key", key)
                .execute();
    }

    @Override
    public void release(Handle handle, String key) {
        handle.createUpdate("delete from idempotency_keys where key = :key")
                .bind("key", key)
                .execute();
    }
}
```

#### C4. `src/main/java/com/rockthecode/ticketing/idempotency/InMemoryIdempotencyStore.java` — NEW

Thirty lines, "the tempting implementation". It passes its test — that is exactly
what makes it dangerous. The flag stays in the config file like a coin on the track.

```java
package com.rockthecode.ticketing.idempotency;

import org.jdbi.v3.core.Handle;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The tempting implementation: a map. No schema, no extra write per booking, and
 * on one instance it is *correct* — putIfAbsent picks exactly one winner, replays
 * work, the tests pass.
 *
 * It ignores every Handle it is given: claims neither join the booking transaction
 * nor survive the process. The service must release it explicitly on failure
 * paths, and a restart forgets every stored response.
 */
public final class InMemoryIdempotencyStore implements IdempotencyStore {

    private final ConcurrentHashMap<String, Record> records = new ConcurrentHashMap<>();

    @Override
    public boolean tryClaim(Handle ignored, String key, long customerId, String requestHash) {
        return records.putIfAbsent(key, new Record(requestHash, null, null, null)) == null;
    }

    @Override
    public Optional<Record> find(Handle ignored, String key) {
        return Optional.ofNullable(records.get(key));
    }

    @Override
    public void storeResponse(Handle ignored, String key, int statusCode, String responseBody, long bookingId) {
        records.computeIfPresent(key, (k, existing) ->
                new Record(existing.requestHash(), statusCode, responseBody, bookingId));
    }

    @Override
    public void release(Handle ignored, String key) {
        records.remove(key);
    }
}
```

#### C5. `src/main/java/com/rockthecode/ticketing/service/IdempotencyInFlightException.java` — NEW

Honest uncertainty, given a name: we will not run the intent twice, and we will not
guess.

```java
package com.rockthecode.ticketing.service;

/**
 * The original request with this key is still executing and its outcome is unknown.
 * Honest uncertainty: we will not run the intent twice, and we will not guess.
 */
public class IdempotencyInFlightException extends RuntimeException {

    public IdempotencyInFlightException(String key) {
        super("the request with Idempotency-Key '" + key
                + "' is still in flight; retry shortly to receive its result");
    }
}
```

#### C6. `src/main/java/com/rockthecode/ticketing/service/IdempotencyKeyReuseException.java` — NEW

The uncontested half of the design: same key, different request is a client bug, and
silent misuse is how client bugs become money bugs.

```java
package com.rockthecode.ticketing.service;

/** Same Idempotency-Key, different request — a client bug worth a loud, precise error. */
public class IdempotencyKeyReuseException extends RuntimeException {

    public IdempotencyKeyReuseException(String key) {
        super("Idempotency-Key '" + key + "' was already used for a DIFFERENT request; "
                + "keys must be unique per intent — generate a fresh one");
    }
}
```

#### C7. `src/main/java/com/rockthecode/ticketing/config/AppConfig.java` — EDITED

One new validated key, `idempotency.store` (db|memory, default db). **This is a
record: the canonical constructor changes and every test that builds one positionally
stops compiling** (gotcha 10) — the compiler finds them all; budget two minutes.

```diff
@@
-        String bookingIsolationLevel
+        String bookingIsolationLevel,
+        String idempotencyStore
 ) {
@@
     private static final Set<String> ISOLATION_LEVELS =
             Set.of("READ_COMMITTED", "REPEATABLE_READ", "SERIALIZABLE");
+    private static final Set<String> IDEMPOTENCY_STORES = Set.of("db", "memory");
@@
+        // where "has this booking intent already run?" lives: db (durable, default)
+        // or memory (in-process)
+        String idempotencyStore = properties.getProperty("idempotency.store", "db").trim().toLowerCase();
+        if (!IDEMPOTENCY_STORES.contains(idempotencyStore)) {
+            errors.add("idempotency.store must be one of " + IDEMPOTENCY_STORES
+                    + ", got '" + idempotencyStore + "'");
+        }
+
         if (!errors.isEmpty()) {
             throw new InvalidConfigException(errors);
         }
         return new AppConfig(dbUrl, dbUser, dbPassword, dbPoolSize,
                 connectionTimeoutMs, validationTimeoutMs, httpPort, logLevel,
-                paymentBaseUrl, paymentTimeoutMs, bookingIsolationLevel);
+                paymentBaseUrl, paymentTimeoutMs, bookingIsolationLevel, idempotencyStore);
     }
@@
-                + ", bookingIsolationLevel=" + bookingIsolationLevel;
+                + ", bookingIsolationLevel=" + bookingIsolationLevel
+                + ", idempotencyStore=" + idempotencyStore;
```

#### C8. `config/application.properties` and `config/docker.properties` — EDITED

The same three lines in both files. The flag stays visible in the config: it is the
planted debt S8 collects.

```diff
--- a/config/application.properties
+++ b/config/application.properties
@@
 payment.base-url=http://localhost:9090
 payment.timeout-ms=2000
+
+# where "has this booking intent already run?" lives: db (durable) | memory (in-process)
+idempotency.store=db
```

```diff
--- a/config/docker.properties
+++ b/config/docker.properties
@@
 payment.base-url=http://payment-sim:9090
 payment.timeout-ms=2000
 db.booking-isolation-level=READ_COMMITTED
+
+# where "has this booking intent already run?" lives: db (durable) | memory (in-process)
+idempotency.store=db
```

#### C9. `src/test/java/com/rockthecode/ticketing/TestDatabase.java` and `LastSeatRaceIT.java` — EDITED

The compiler errors from C7, fixed. `LastSeatRaceIT` also builds a `BookingService`
directly, so it needs the three new constructor arguments C10 adds — write C10
first if you prefer a compiling tree at every step.

```diff
--- a/src/test/java/com/rockthecode/ticketing/TestDatabase.java
+++ b/src/test/java/com/rockthecode/ticketing/TestDatabase.java
@@
         return new AppConfig(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword(),
-                4, 5_000, 1_000, 0, "INFO", paymentBaseUrl, 1_000, "READ_COMMITTED");
+                4, 5_000, 1_000, 0, "INFO", paymentBaseUrl, 1_000, "READ_COMMITTED", "db");
```

```diff
--- a/src/test/java/com/rockthecode/ticketing/LastSeatRaceIT.java
+++ b/src/test/java/com/rockthecode/ticketing/LastSeatRaceIT.java
@@
+import com.rockthecode.ticketing.idempotency.DbIdempotencyStore;
@@
         AppConfig config = new AppConfig(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword(),
-                16, 5_000, 1_000, 0, "INFO", TestPaymentSim.baseUrl(), 1_000, "READ_COMMITTED");
+                16, 5_000, 1_000, 0, "INFO", TestPaymentSim.baseUrl(), 1_000, "READ_COMMITTED", "db");
         root = CompositionRoot.create(config);
         bookings = new BookingService(root.jdbi(), new EventRepository(), new SeatRepository(),
                 new SectionRepository(), new BookingRepository(), new PaymentRepository(),
                 new PaymentGateway(TestPaymentSim.baseUrl(), 1_000, root.objectMapper()),
-                TransactionIsolationLevel.READ_COMMITTED);
+                TransactionIsolationLevel.READ_COMMITTED,
+                new DbIdempotencyStore(), root.objectMapper(), 2_000);
```

#### C10. `src/main/java/com/rockthecode/ticketing/service/BookingService.java` — EDITED (the heart)

This is the file the student types from scratch, so it is given in full rather than
as a diff: the new imports, the new fields and constructor, the two nested types,
both `book(...)` overloads, `executeIntent(...)` (the old `book` body, renamed, with
the claim and settle changes), and every new private helper.

The four beats to narrate: the **claim is the first statement of txn 1** so key and
inventory commit or roll back together; the response is **serialized once, here**
(gotcha 2), and those exact bytes are both the live response and the stored replay;
a **decline releases the key** because no money moved; and a **gateway timeout holds
it** because the outcome is genuinely unknown.

New imports:

```diff
@@
+import com.fasterxml.jackson.core.JsonProcessingException;
+import com.fasterxml.jackson.databind.ObjectMapper;
+import com.rockthecode.ticketing.auth.Tokens;
 import com.rockthecode.ticketing.domain.BookingConfirmation;
 import com.rockthecode.ticketing.domain.BookingStatus;
+import com.rockthecode.ticketing.idempotency.IdempotencyStore;
```

Fields and constructor:

```java
    private final TransactionIsolationLevel claimIsolation;
    private final IdempotencyStore idempotency;
    private final ObjectMapper objectMapper;
    // how long a duplicate request waits for the original's outcome before giving
    // up with 409 IN_FLIGHT — must exceed the gateway's worst case (timeout + margin)
    private final long replayWaitMs;

    public BookingService(Jdbi jdbi, EventRepository events, SeatRepository seats,
                          SectionRepository sections, BookingRepository bookings,
                          PaymentRepository payments, PaymentGateway gateway,
                          TransactionIsolationLevel claimIsolation,
                          IdempotencyStore idempotency, ObjectMapper objectMapper,
                          long replayWaitMs) {
        this.jdbi = jdbi;
        this.events = events;
        this.seats = seats;
        this.sections = sections;
        this.bookings = bookings;
        this.payments = payments;
        this.gateway = gateway;
        this.claimIsolation = claimIsolation;
        this.idempotency = idempotency;
        this.objectMapper = objectMapper;
        this.replayWaitMs = replayWaitMs;
    }
```

The two new nested types — note `KeyHeldSignal` carries no stack trace and never
leaves the class (gotcha 4):

```java
    /** A booking call either executed the intent or replayed a previous execution. */
    public sealed interface BookingResult {
        /** Executed now. responseBody is the serialized confirmation — the exact bytes stored for replay. */
        record Fresh(BookingConfirmation confirmation, String responseBody) implements BookingResult {}
        /** A previous execution's stored response, returned verbatim. */
        record Replayed(int statusCode, String responseBody) implements BookingResult {}
    }

    // control flow, not an error: txn 1 found the idempotency key already claimed
    private static final class KeyHeldSignal extends RuntimeException {
        private KeyHeldSignal() {
            super(null, null, false, false); // no stack trace; never leaves this class
        }
    }
```

Both `book(...)` overloads, in full — the keyless one keeps every pre-S4 caller
working, the keyed one is the loser-path decision tree from §6.4:

```java
    /** Keyless convenience: one attempt, no replay — the pre-idempotency behavior. */
    public BookingConfirmation book(long customerId, long eventId,
                                    List<Long> seatIds, List<StandingOrder> standing) {
        return ((BookingResult.Fresh) book(customerId, eventId, seatIds, standing, null)).confirmation();
    }

    public BookingResult book(long customerId, long eventId,
                              List<Long> seatIds, List<StandingOrder> standing,
                              String idempotencyKey) {
        if (idempotencyKey == null) {
            return executeIntent(customerId, eventId, seatIds, standing, null, null);
        }
        // why: the hash makes the KEY the identity of an intent, not of a request —
        // same key + same hash = retry (replay it), same key + different hash = bug (422)
        String requestHash = requestHash(customerId, eventId, seatIds, standing);
        long deadline = System.nanoTime() + replayWaitMs * 1_000_000L;

        while (true) {
            try {
                return executeIntent(customerId, eventId, seatIds, standing,
                        idempotencyKey, requestHash);
            } catch (KeyHeldSignal held) {
                var existing = jdbi.withHandle(h -> idempotency.find(h, idempotencyKey));
                if (existing.isEmpty()) {
                    continue; // the holder released it (failed attempt) — claim it fresh
                }
                if (!existing.get().requestHash().equals(requestHash)) {
                    throw new IdempotencyKeyReuseException(idempotencyKey);
                }
                if (existing.get().completed()) {
                    return new BookingResult.Replayed(
                            existing.get().statusCode(), existing.get().responseBody());
                }
                // in flight: the original is still charging. Wait for ITS outcome
                // rather than running the intent twice — that is the whole point.
                if (System.nanoTime() > deadline) {
                    throw new IdempotencyInFlightException(idempotencyKey);
                }
                sleepQuietly(40);
            }
        }
    }
```

`executeIntent(...)` — the old `book` body, renamed, with the claim, the settle and
the hold. Note the `catch (KeyHeldSignal held) { throw held; }` **before** the
generic catch: the marker must never reach `translateClaimFailure` (gotcha 4), and
`releaseKeyQuietly` must run on the real-failure path (gotcha 6):

```java
    /**
     * The three-step checkout. The idempotency-key claim, when a key is present,
     * runs as the FIRST statement of the claim transaction: the key and the
     * inventory are claimed atomically, so a rolled-back claim frees the key with
     * no bookkeeping (in the db store; the memory store needs the explicit release).
     */
    private BookingResult executeIntent(long customerId, long eventId,
                                        List<Long> seatIds, List<StandingOrder> standing,
                                        String idempotencyKey, String requestHash) {
        // ----- txn 1: claim inventory, booking born PENDING ---------------------
        Claim claim;
        try {
            claim = jdbi.inTransaction(claimIsolation, handle -> {
                if (idempotencyKey != null
                        && !idempotency.tryClaim(handle, idempotencyKey, customerId, requestHash)) {
                    throw new KeyHeldSignal();
                }
                return claimInventory(handle, customerId, eventId, seatIds, standing);
            });
        } catch (KeyHeldSignal held) {
            throw held;
        } catch (RuntimeException e) {
            releaseKeyQuietly(idempotencyKey);
            throw translateClaimFailure(e);
        }

        // why: txn 1 is committed before the charge so no pooled DB connection is
        // held while waiting on an external service.
        PaymentGateway.ChargeResult charge;
        try {
            charge = gateway.charge(claim.total(), "booking-" + claim.bookingId());
        } catch (PaymentGatewayException e) {
            // NOTE: the idempotency key stays claimed. The gateway may have taken the
            // money after we hung up — the outcome is UNKNOWN, so retries get "in
            // flight", not a second charge. Resolving unknowns is reconciliation work.
            log.warn("gateway unreachable; booking {} left PENDING", claim.bookingId(), e);
            throw new PaymentUnavailableException(claim.bookingId(), e);
        }

        // ----- txn 2: settle ------------------------------------------------------
        if (charge.succeeded()) {
            BookingConfirmation confirmation = new BookingConfirmation(
                    claim.bookingId(), eventId, BookingStatus.CONFIRMED,
                    claim.seats().stream().map(SeatWithPrice::id).toList(),
                    claim.standing(), claim.total(), claim.createdAt());
            // serialized ONCE, here: these exact bytes are the response now and the
            // replay forever — stored in the same transaction that confirms the booking
            String responseBody = serialize(confirmation);
            jdbi.useTransaction(handle -> {
                payments.insert(handle, claim.bookingId(), claim.total(), "SUCCEEDED", charge.paymentId());
                bookings.updateStatus(handle, claim.bookingId(), BookingStatus.CONFIRMED);
                if (idempotencyKey != null) {
                    idempotency.storeResponse(handle, idempotencyKey, 201, responseBody, claim.bookingId());
                }
            });
            // why: logged after COMMIT — a booking is only news once it is durable.
            log.info("booking confirmed: bookingId={}, customerId={}, eventId={}, seats={}, standing={}, totalMinorUnits={}",
                    claim.bookingId(), customerId, eventId, confirmation.seatIds(), standing, claim.total());
            return new BookingResult.Fresh(confirmation, responseBody);
        }

        jdbi.useTransaction(handle -> {
            payments.insert(handle, claim.bookingId(), claim.total(), "DECLINED", charge.paymentId());
            bookings.updateStatus(handle, claim.bookingId(), BookingStatus.FAILED);
            if (!seatIds.isEmpty()) {
                seats.markAvailable(handle, seatIds);
            }
            bookings.deleteTicketLines(handle, claim.bookingId());
            if (idempotencyKey != null) {
                // declined = terminal, no money moved: un-burn the key so a retry
                // (say, after the customer fixes their card) is a fresh attempt
                idempotency.release(handle, idempotencyKey);
            }
        });
        log.info("booking failed (payment declined): bookingId={}, customerId={}, eventId={}",
                claim.bookingId(), customerId, eventId);
        throw new PaymentDeclinedException(claim.bookingId());
    }
```

The new private helpers, verbatim — the canonical fingerprint (order-independent by
construction), the single serialization point, the explicit memory-store release,
and the bounded wait:

```java
    /** Canonical fingerprint of an intent: same inputs, same hash, order-independent. */
    private static String requestHash(long customerId, long eventId,
                                      List<Long> seatIds, List<StandingOrder> standing) {
        String canonical = customerId + "|" + eventId
                + "|seats=" + seatIds.stream().sorted().map(String::valueOf).collect(Collectors.joining(","))
                + "|standing=" + standing.stream()
                        .sorted(java.util.Comparator.comparingLong(StandingOrder::sectionId))
                        .map(order -> order.sectionId() + ":" + order.quantity())
                        .collect(Collectors.joining(","));
        return Tokens.sha256Hex(canonical);
    }

    private String serialize(BookingConfirmation confirmation) {
        try {
            return objectMapper.writeValueAsString(confirmation);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not serialize booking confirmation", e);
        }
    }

    private void releaseKeyQuietly(String idempotencyKey) {
        if (idempotencyKey != null) {
            jdbi.useHandle(handle -> idempotency.release(handle, idempotencyKey));
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis); // a parked virtual thread — waiting is cheap
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for an in-flight idempotent request", e);
        }
    }
```

Everything else in the file — `claimInventory`, `validateStandingSections`,
`translateClaimFailure`, `sqlStateOf`, `rejectUnknownOrForeignSeats`,
`bookingsForCustomer`, the `Claim` record — is unchanged from `s3`.

#### C11. `src/main/java/com/rockthecode/ticketing/bootstrap/CompositionRoot.java` — EDITED (idempotency wiring)

The flag picks the implementation at startup; the duplicate's wait bound is derived
from the gateway timeout so it always outwaits the original's worst case (gotcha 8).

```diff
@@
+import com.rockthecode.ticketing.idempotency.DbIdempotencyStore;
+import com.rockthecode.ticketing.idempotency.IdempotencyStore;
+import com.rockthecode.ticketing.idempotency.InMemoryIdempotencyStore;
@@
         BearerAuth bearerAuth = new BearerAuth(sessionStore, jdbi, partnerRepository);
+        IdempotencyStore idempotencyStore = "memory".equals(config.idempotencyStore())
+                ? new InMemoryIdempotencyStore()
+                : new DbIdempotencyStore();
@@
         BookingService bookingService = new BookingService(jdbi, eventRepository, seatRepository,
                 sectionRepository, bookingRepository, paymentRepository, paymentGateway,
-                org.jdbi.v3.core.transaction.TransactionIsolationLevel.valueOf(config.bookingIsolationLevel()));
+                org.jdbi.v3.core.transaction.TransactionIsolationLevel.valueOf(config.bookingIsolationLevel()),
+                idempotencyStore, objectMapper,
+                // a duplicate must outwait the original's worst case at the gateway
+                config.paymentTimeoutMs() + 1_000);
```

#### C12. `src/main/java/com/rockthecode/ticketing/http/BookingController.java` — EDITED (idempotency parts)

Header validation (8–128 characters), then the Fresh/Replayed switch. Both branches
write the **same stored bytes** with `.result(...)`, never `.json(object)` — letting
the framework re-serialize would break the byte-identical contract (gotcha 2). Only
the replay carries `Idempotency-Replayed: true`; that header is the only difference
the retry can observe.

```diff
@@
-import com.rockthecode.ticketing.domain.BookingConfirmation;
 import com.rockthecode.ticketing.domain.StandingOrder;
@@
     public void create(Context ctx) {
         long customerId = auth.requireCustomer(ctx);
         long eventId = Params.pathLong(ctx, "id");
+        String idempotencyKey = idempotencyKey(ctx);
         BookingRequest request = parseBody(ctx);
@@
-        BookingConfirmation confirmation = bookings.book(customerId, eventId, seatIds, standing);
-        ctx.status(201).json(confirmation);
+        switch (bookings.book(customerId, eventId, seatIds, standing, idempotencyKey)) {
+            // fresh and replayed responses go out as the SAME stored bytes — the
+            // whole idempotency contract is "the retry cannot tell the difference"
+            case BookingService.BookingResult.Fresh fresh ->
+                    ctx.status(201).contentType("application/json").result(fresh.responseBody());
+            case BookingService.BookingResult.Replayed replayed -> ctx.status(replayed.statusCode())
+                    .contentType("application/json")
+                    .header("Idempotency-Replayed", "true")
+                    .result(replayed.responseBody());
+        }
     }
@@
+    private static String idempotencyKey(Context ctx) {
+        String key = ctx.header("Idempotency-Key");
+        if (key == null) {
+            return null;
+        }
+        key = key.trim();
+        if (key.length() < 8 || key.length() > 128) {
+            throw new ValidationException("Idempotency-Key",
+                    "must be 8..128 characters (a UUID is a fine choice)");
+        }
+        return key;
+    }
+
```

#### C13. `src/main/java/com/rockthecode/ticketing/http/ErrorMapper.java` — EDITED (422 + 409)

Two new codes on top of commit A's 403. Reuse is 422 (a client bug, must be loud);
in-flight is 409 (retryable, honest).

```diff
@@
 import com.rockthecode.ticketing.service.ConflictException;
+import com.rockthecode.ticketing.service.IdempotencyInFlightException;
+import com.rockthecode.ticketing.service.IdempotencyKeyReuseException;
 import com.rockthecode.ticketing.service.NotFoundException;
@@
         app.exception(ForbiddenException.class, (e, ctx) ->
                 respond(ctx, 403, "FORBIDDEN", e.getMessage(), null));
+        app.exception(IdempotencyKeyReuseException.class, (e, ctx) ->
+                respond(ctx, 422, "IDEMPOTENCY_KEY_REUSE", e.getMessage(), null));
+        app.exception(IdempotencyInFlightException.class, (e, ctx) ->
+                respond(ctx, 409, "IDEMPOTENCY_KEY_IN_FLIGHT", e.getMessage(), null));
```

#### C14. `docs/api.md` — EDITED

The catalog contract test forces this edit — let it fail once on camera before you
write it. Three new codes (`FORBIDDEN` from commit A, plus the two idempotency
codes) and the published idempotency contract.

````diff
@@ ## Authentication
-`POST /v1/auth/login` with `{email, password}` returns `{token, customer}`. Send the
-token as `Authorization: Bearer <token>` on endpoints marked **auth** below. Tokens
-are opaque; do not parse them.
+Two consumer types, one header:
+
+- **Customers** log in: `POST /v1/auth/login` with `{email, password}` returns
+  `{token, customer}`. The session token dies with the server process.
+- **Partners** hold a static token (`tk_live_…`) issued out of band. It never
+  expires on its own and is revoked server-side; a revoked token gets
+  `403 FORBIDDEN` (distinct from `401`: we know who you are, the answer is no).
+  A partner acts through its service account — bookings it creates belong to it.
+
+Either way: `Authorization: Bearer <token>` on endpoints marked **auth** below.
+Tokens are opaque; do not parse them. See `docs/security.md` for the threat model.
@@ (after the bookings endpoint section)
+### Idempotency (strongly recommended for machine callers)
+
+Send an `Idempotency-Key` header (8–128 chars; a UUID per **intent**, not per
+request). The guarantee: **one key, at most one executed booking** —
+
+- Retrying the same key + same body returns the original response **byte-identical**,
+  marked with `Idempotency-Replayed: true`. Nothing is booked or charged again.
+- Concurrent duplicates wait for the original and receive its result; if the
+  original is still unresolved after a bound, they get `409
+  IDEMPOTENCY_KEY_IN_FLIGHT` — retry to collect the outcome.
+- Same key with a **different** body is a client bug: `422 IDEMPOTENCY_KEY_REUSE`.
+- Terminal failures that moved no money (a `409` conflict, a `402` decline) release
+  the key: retrying it is a fresh attempt.
+
+Without a key, a retry after a timeout can execute the intent twice — with a card
+charge each time. Machine callers that retry MUST send keys.
+
+```mermaid
+sequenceDiagram
+    participant P as Partner (timeout + retry)
+    participant A as API
+    P->>A: POST bookings, Idempotency-Key: K
+    Note over P: times out — outcome unknown
+    P->>A: POST bookings, Idempotency-Key: K (retry)
+    Note over A: K is claimed — wait for the original, don't re-execute
+    A-->>P: 201, the ORIGINAL response, Idempotency-Replayed: true
+```
+
@@ (the error catalog table)
 | `PAYMENT_DECLINED` | 402 | the gateway declined the charge; nothing was booked |
+| `FORBIDDEN` | 403 | the credential is recognized and the access is refused (e.g. a disabled partner) |
 | `NOT_FOUND` | 404 | no such resource, or no such route |
@@
 | `BOOKING_CONFLICT` | 409 | another booking raced yours; nothing was charged — safe to retry |
+| `IDEMPOTENCY_KEY_IN_FLIGHT` | 409 | the original request with this key is still executing; retry to collect its result |
+| `IDEMPOTENCY_KEY_REUSE` | 422 | this key was already used for a different request; keys are per-intent |
 | `INTERNAL_ERROR` | 500 | unexpected server fault; report the `traceId` |
````

#### C15. `src/test/java/com/rockthecode/ticketing/IdempotencyIT.java` — NEW

Seven tests. Camera highlights: `sixteenSimultaneousRequestsWithOneKeyExecuteExactly
Once` (barrier, 1 booking, 2 standing tickets not 32, all sixteen callers see the
same bytes), `aFailedClaimDoesNotBurnTheKey`, and
`theMemoryStoreGivesTheSameSemanticsOnOneInstance` — which **passes**. Let that sit.

```java
package com.rockthecode.ticketing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rockthecode.ticketing.bootstrap.CompositionRoot;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The S4 guarantee, pinned: one Idempotency-Key = at most one executed booking
 * intent. Replays are byte-identical; concurrent duplicates converge on the one
 * execution; reused keys are a loud 422; failed attempts un-burn the key.
 */
class IdempotencyIT {

    static CompositionRoot root;
    static Javalin server;
    static HttpClient http;
    static ObjectMapper json;
    static String baseUrl;

    @BeforeAll
    static void start() {
        root = CompositionRoot.create(TestDatabase.config(TestPaymentSim.baseUrl()));
        server = App.buildServer(root);
        server.start(0);
        baseUrl = "http://localhost:" + server.port();
        http = HttpClient.newHttpClient();
        json = new ObjectMapper();
    }

    @AfterAll
    static void stop() {
        server.stop();
        root.close();
    }

    @BeforeEach
    void cleanDatabase() {
        Fixtures.truncateAll(root.jdbi());
    }

    @AfterEach
    void resetPaymentSim() {
        TestPaymentSim.resetKnobs();
    }

    @Test
    void sameKeyReplaysTheExactSameBytesAndChargesOnce() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        String body = "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0));

        HttpResponse<String> first = book(event.eventId(), body, token, "replay-test-key-1");
        assertEquals(201, first.statusCode());

        HttpResponse<String> second = book(event.eventId(), body, token, "replay-test-key-1");
        assertEquals(201, second.statusCode());
        assertEquals("true", second.headers().firstValue("Idempotency-Replayed").orElse(null),
                "the replay must identify itself");
        assertEquals(first.body(), second.body(), "replay must be byte-identical");

        root.jdbi().useHandle(h -> {
            assertEquals(1, h.createQuery("select count(*) from bookings").mapTo(Long.class).one());
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                    .mapTo(Long.class).one(), "one intent, one charge");
        });
    }

    @Test
    void sixteenSimultaneousRequestsWithOneKeyExecuteExactlyOnce() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        long sectionId = Fixtures.standingSection(root.jdbi(), event.eventId(), event.tierId(), 100);
        String token = loginAs("crowd@test.com");
        String body = "{\"standing\": [{\"sectionId\": %d, \"quantity\": 2}]}".formatted(sectionId);

        int threads = 16;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        Set<String> bodies = ConcurrentHashMap.newKeySet();
        AtomicInteger non201 = new AtomicInteger();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        HttpResponse<String> response = book(event.eventId(), body, token, "storm-key");
                        if (response.statusCode() == 201) {
                            bodies.add(response.body());
                        } else {
                            non201.incrementAndGet();
                        }
                    } catch (Exception e) {
                        non201.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            go.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "storm did not finish");
        }

        assertEquals(0, non201.get(), "every duplicate converges on the one result");
        assertEquals(1, bodies.size(), "all sixteen callers saw the same bytes");
        root.jdbi().useHandle(h -> {
            assertEquals(1, h.createQuery("select count(*) from bookings").mapTo(Long.class).one(),
                    "sixteen requests, ONE booking");
            assertEquals(2, h.createQuery("select count(*) from standing_tickets").mapTo(Long.class).one(),
                    "the intent's 2 tickets, not 32");
            assertEquals(1, h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                    .mapTo(Long.class).one(), "one charge");
        });
    }

    @Test
    void sameKeyWithADifferentRequestIsA422() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");

        assertEquals(201, book(event.eventId(),
                "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0)), token, "reuse-key").statusCode());

        HttpResponse<String> reused = book(event.eventId(),
                "{\"seatIds\": [%d]}".formatted(event.seatIds().get(1)), token, "reuse-key");
        assertEquals(422, reused.statusCode());
        assertEquals("IDEMPOTENCY_KEY_REUSE", json.readTree(reused.body()).get("code").asText());
    }

    @Test
    void aFailedClaimDoesNotBurnTheKey() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        long seat = event.seatIds().get(0);
        assertEquals(201, book(event.eventId(), "{\"seatIds\": [%d]}".formatted(seat), token, "first-key").statusCode());

        // the same seat under a NEW key: claim fails with 409, nothing was charged...
        HttpResponse<String> conflict = book(event.eventId(), "{\"seatIds\": [%d]}".formatted(seat), token, "second-key");
        assertEquals(409, conflict.statusCode());
        root.jdbi().useHandle(h -> assertEquals(0,
                h.createQuery("select count(*) from idempotency_keys where key = 'second-key'")
                        .mapTo(Long.class).one(), "a rolled-back claim releases its key"));

        // ...so the key is free to carry a corrected intent
        assertEquals(201, book(event.eventId(),
                "{\"seatIds\": [%d]}".formatted(event.seatIds().get(1)), token, "second-key").statusCode());
    }

    @Test
    void aDeclinedPaymentUnburnsTheKeySoTheRetryIsAFreshAttempt() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("grace@test.com");
        String body = "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0));

        TestPaymentSim.get().setDeclineRate(1.0);
        assertEquals(402, book(event.eventId(), body, token, "declined-key").statusCode());
        root.jdbi().useHandle(h -> assertEquals(0,
                h.createQuery("select count(*) from idempotency_keys").mapTo(Long.class).one(),
                "declined = terminal, no money moved — the key is released"));

        // customer fixes their card; the SAME key now executes a fresh attempt
        TestPaymentSim.get().setDeclineRate(0.0);
        assertEquals(201, book(event.eventId(), body, token, "declined-key").statusCode());
        root.jdbi().useHandle(h -> assertEquals(1,
                h.createQuery("select count(*) from payments where status = 'SUCCEEDED'")
                        .mapTo(Long.class).one()));
    }

    @Test
    void keylessRequestsBehaveExactlyAsBefore() throws Exception {
        var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
        String token = loginAs("ada@test.com");
        String body = "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0));

        assertEquals(201, book(event.eventId(), body, token, null).statusCode());
        // the un-keyed retry of the same request is the OLD failure mode: 409, because
        // the seat is taken — nothing replays, nothing deduplicates
        assertEquals(409, book(event.eventId(), body, token, null).statusCode());
        root.jdbi().useHandle(h -> assertEquals(0,
                h.createQuery("select count(*) from idempotency_keys").mapTo(Long.class).one()));
    }

    @Test
    void theMemoryStoreGivesTheSameSemanticsOnOneInstance() throws Exception {
        // idempotency.store=memory — correct on a single instance, which is exactly
        // what makes it tempting. (What it costs is a later station's subject.)
        var pg = TestDatabase.get();
        var memoryConfig = new com.rockthecode.ticketing.config.AppConfig(
                pg.getJdbcUrl(), pg.getUsername(), pg.getPassword(),
                4, 5_000, 1_000, 0, "INFO", TestPaymentSim.baseUrl(), 1_000,
                "READ_COMMITTED", "memory");
        CompositionRoot memoryRoot = CompositionRoot.create(memoryConfig);
        Javalin memoryServer = App.buildServer(memoryRoot).start(0);
        try {
            var event = Fixtures.smallEvent(root.jdbi(), 3, 2500);
            long customerId = Fixtures.customer(root.jdbi(), "mem@test.com");
            String token = memoryRoot.sessionStore().create(customerId);
            String body = "{\"seatIds\": [%d]}".formatted(event.seatIds().get(0));
            String url = "http://localhost:" + memoryServer.port();

            HttpResponse<String> first = http.send(HttpRequest.newBuilder(
                            URI.create(url + "/v1/events/" + event.eventId() + "/bookings"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .header("Idempotency-Key", "memory-key-1")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> second = http.send(HttpRequest.newBuilder(
                            URI.create(url + "/v1/events/" + event.eventId() + "/bookings"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .header("Idempotency-Key", "memory-key-1")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(201, first.statusCode());
            assertEquals(201, second.statusCode());
            assertEquals(first.body(), second.body(), "replays work — on THIS instance");
            root.jdbi().useHandle(h -> {
                assertEquals(1, h.createQuery("select count(*) from bookings").mapTo(Long.class).one());
                assertEquals(0, h.createQuery("select count(*) from idempotency_keys").mapTo(Long.class).one(),
                        "nothing durable: the map is the only record, and it dies with the process");
            });
        } finally {
            memoryServer.stop();
            memoryRoot.close();
        }
    }

    // --- helpers -------------------------------------------------------------

    private String loginAs(String email) {
        long customerId = Fixtures.customer(root.jdbi(), email);
        return root.sessionStore().create(customerId);
    }

    private HttpResponse<String> book(long eventId, String body, String token, String idempotencyKey)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/v1/events/" + eventId + "/bookings"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
```

#### C16. `labs/gauntlet/gauntlet.sh` — EDITED (three new weapons)

Weapons 7, 8 and 9: the retry storm (one key twice → one booking, one charge,
byte-identical replay), key reuse (different body under a used key → 422), and the
stranger at the gate (no token → 401, revoked partner token → 403). Nine weapons
bounce off at the end of the chapter.

```bash
#   S4  retry storm          same Idempotency-Key twice -> one booking, one charge,
#                            byte-identical replay
#   S4  key reuse            same key, different request -> 422, nothing executed
#   S4  stranger at gate     no token -> 401; revoked partner token -> 403
```

```bash
# ---- weapon: S4 retry storm --------------------------------------------------
echo "[S4] retry storm: the same booking intent, sent twice with one key..."
PARTNER_TOKEN="tk_live_tickethub_c8f2a9d4e61b7305"   # seeded ACTIVE partner
GKEY="gauntlet-$(date +%s%N)"
read -r SEC4 EV4 < <("${PSQL[@]}" -F' ' -c "
  select sec.id, sec.event_id from sections sec
  join events e on e.id = sec.event_id and e.status = 'ON_SALE'
  where sec.standing_capacity is not null
    and sec.standing_capacity - (select count(*) from standing_tickets st where st.section_id = sec.id) >= 1
  order by sec.id desc limit 1")
if [[ -z "${SEC4:-}" ]]; then
  verdict "S4 retry storm" 1 "no standing room left anywhere — reseed"
else
  BODY4="{\"standing\": [{\"sectionId\": $SEC4, \"quantity\": 1}]}"
  R1=$(curl -s -X POST "$BASE/v1/events/$EV4/bookings" -H "Authorization: Bearer $PARTNER_TOKEN" \
        -H "Idempotency-Key: $GKEY" -H 'Content-Type: application/json' -d "$BODY4")
  R2=$(curl -s -D /tmp/gauntlet-replay-headers -X POST "$BASE/v1/events/$EV4/bookings" \
        -H "Authorization: Bearer $PARTNER_TOKEN" \
        -H "Idempotency-Key: $GKEY" -H 'Content-Type: application/json' -d "$BODY4")
  BID=$(jq -r '.bookingId // empty' <<<"$R1")
  CHARGES=$("${PSQL[@]}" -c "select count(*) from payments where booking_id = ${BID:-0} and status = 'SUCCEEDED'")
  if [[ -n "$BID" && "$R1" == "$R2" ]] \
     && grep -qi '^idempotency-replayed: true' /tmp/gauntlet-replay-headers \
     && [[ "$CHARGES" == 1 ]]; then
    verdict "S4 retry storm" 0 "booking #$BID once, replay byte-identical, exactly 1 charge"
  else
    verdict "S4 retry storm" 1 "bookingId='$BID', bodies match=$([[ "$R1" == "$R2" ]] && echo yes || echo NO), charges=$CHARGES"
  fi
  rm -f /tmp/gauntlet-replay-headers
fi

# ---- weapon: S4 key reuse ------------------------------------------------------
echo "[S4] key reuse: the same key smuggling a different request..."
REUSE=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE/v1/events/$EV4/bookings" \
  -H "Authorization: Bearer $PARTNER_TOKEN" -H "Idempotency-Key: $GKEY" \
  -H 'Content-Type: application/json' -d "{\"standing\": [{\"sectionId\": $SEC4, \"quantity\": 2}]}")
if [[ "$REUSE" == 422 ]]; then
  verdict "S4 key reuse" 0 "different body under a used key -> 422, nothing executed"
else
  verdict "S4 key reuse" 1 "expected 422, got $REUSE"
fi

# ---- weapon: S4 stranger at the gate --------------------------------------------
echo "[S4] stranger at the gate: no credentials, then revoked credentials..."
NOAUTH=$(curl -s -X POST "$BASE/v1/events/$EV4/bookings" -H 'Content-Type: application/json' -d "$BODY4")
REVOKED=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE/v1/events/$EV4/bookings" \
  -H "Authorization: Bearer tk_live_retired_partner_00000000" \
  -H 'Content-Type: application/json' -d "$BODY4")
if [[ "$(jq -r '.code' <<<"$NOAUTH")" == "UNAUTHORIZED" && "$REVOKED" == 403 ]]; then
  verdict "S4 stranger at the gate" 0 "no token -> 401 UNAUTHORIZED; revoked partner -> 403"
else
  verdict "S4 stranger at the gate" 1 "no-token code=$(jq -r '.code' <<<"$NOAUTH"), revoked status=$REVOKED"
fi
```

All three blocks go **after** the S3 strict-consumer weapon and **before** the
`# ---- verdict ----` block. Note that `key reuse` and `stranger at the gate` reuse
`$SEC4`, `$EV4`, `$BODY4` and `$GKEY` from the retry storm — keep the order.

#### C17. `labs/gauntlet/README.md` — EDITED

Three rows in the weapons table, so the list reads aloud correctly at nine.

```diff
 | strict consumer | S3 | partner-sim's shape checks — the whole `docs/api.md` contract — all pass |
+| retry storm | S4 | the same intent sent twice under one Idempotency-Key → one booking, one charge, byte-identical replay |
+| key reuse | S4 | the same key smuggling a different request → 422, nothing executed |
+| stranger at the gate | S4 | no token → 401 with a structured body; a revoked partner token → 403 |
```

---

### Build order gotchas

Only the ones that bite while you are *writing* the code. Numbers match the Gotchas
list in `stations/s4.md`.

1. **gotcha 10 — `AppConfig` is a record.** Adding `idempotencyStore` changes the
   canonical constructor, so every test that builds one positionally stops compiling
   (`TestDatabase`, `LastSeatRaceIT`, and `IdempotencyIT`'s memory-store test).
   The compiler finds them all; budget the two minutes.
2. **gotcha 1 — `response_body` is TEXT, not jsonb.** jsonb normalizes key order and
   whitespace at write time; the replay would be semantically equal but
   byte-different, and both the IT and partner-sim's replay audit compare bytes.
3. **gotcha 2 — serialize once, in the service.** The stored bytes and the live
   response must be the same serialization: the controller writes
   `.result(responseBody)`, never `.json(confirmation)`. Letting the framework
   re-serialize is a silent byte-level break.
4. **gotcha 4 — `KeyHeldSignal` must be caught by exact type, first.** It is a
   control-flow marker with no stack trace that never leaves `BookingService`; if it
   falls through to `translateClaimFailure` you get 500s with empty messages.
5. **gotcha 6 — the memory store must be released explicitly on failure paths.** A
   map does not roll back. `releaseKeyQuietly` in the claim-failure catch is a
   harmless no-op for the db store and the only thing standing between a failed
   claim and a permanently poisoned key for the map.
6. **gotcha 11 — do not hash tokens with PBKDF2.** `Tokens` stays separate from
   `Passwords`: ~50ms per request on every partner call, for zero security gain on a
   256-bit random string. Watch for anyone "helpfully unifying" the hashing.
7. **gotcha 3 — `ON CONFLICT DO NOTHING` *waits* on an in-flight duplicate.** That
   blocking is the dedup barrier and is intended; under `REPEATABLE_READ` the same
   collision can instead surface as a 40001, which S2's `translateClaimFailure`
   already turns into a retryable 409. Knobs compose; know the path.
8. **gotcha 8 — the wait bound must outlast the gateway.** `CompositionRoot` passes
   `config.paymentTimeoutMs() + 1_000` as `replayWaitMs`; a duplicate has to outwait
   the original's worst case, or a legitimate retry gets a spurious 409 IN_FLIGHT.
