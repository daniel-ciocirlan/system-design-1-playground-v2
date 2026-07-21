# Act 3 — The Second Interview (recording plan)

**What this is:** the same prompt, answered again. *"Design a ticketing system
for high-demand events. Handle a popular on-sale."* Same loop — requirements,
estimation, API, design, deep dives — same person, twenty hours later. Act 1
was the answer that passes the interview; Act 3 is the answer that ends it.
The difference between the two recordings *is the product*, made audible.

**Where it sits:** after S12's closing ritual. S12 made the *numbers* answer
to S0; Act 3 makes the *words* answer to Act 1.

**The one rule (tone):** no gloating, ever. Act 1's answer was good — it was
hired. The framing sentence, said once at the top: "Nothing in the first
interview was stupid. It was a table of contents. Here's the book." Every
segment treats the Act 1 clip with respect and then *adds the scar tissue* —
the verdict is always "here's the word that turned out to be load-bearing,"
never "here's where we were dumb."

**Production shape:** one session, **~90–110 min finished**, in five parts:
the debt paid (cold open) → the second interview proper (side-by-side) → the
ledger ceremony → the harvest (names, napkin 2.0, canon transfer, procedure)
→ the send-off. Record the second-interview answer takes fresh and clean
(they double as standalone marketing clips), then intercut with the kept Act 1
raw takes in the edit.

**Artifacts this act mints (student-facing):**
- `docs/interview/claims.md` — final state: all sixteen verdicts struck
  through, plus the resolved "claims nobody made" section.
- `docs/patterns.md` — the Pattern Index (the naming pass; skeleton below).
- `docs/interview/napkin2.md` — the corrected estimation sheet with the
  multipliers physics taught.
- `docs/interview/crosswalk.md` — the canon transfer table.

---

## Part 1 — The debt paid (4–5 min)

**Cold open mirrors Act 1's:** the same four numbers, same typography —
`52×` · `45,600` · `32.6s` · `×19` — but now each gets its one sentence:

- **52×** — what a *sold-out* neighbor's failing retries did to a bystander's
  p99 (C1's missing half — the crowd that stays).
- **45,600** — what one word ("inside") cost when an idempotency key was
  claimed outside the transaction: double the money for one intent (C6).
- **32.6s** — how long two *individually correct* layers — invalidation and
  replica routing — lied together after re-caching the past (C11).
- **×19** — the factor between "cross-region adds one round trip" and what a
  checkout actually pays (C4).

"Twenty hours ago these were teasers. Now they're scars. Let's take the
interview again."

## Part 2 — The second interview, side-by-side (35–40 min)

The loop, re-run. **Editing grammar, fixed for the whole part:** title card
with the interviewer question → 15–20s Act 1 clip (the confident original) →
hard cut to the new answer, delivered fresh. The new answers below are the
scripts — each is the Act 1 claim re-spoken with its scar and its number.
These are the course's design-review lines re-keyed to the ledger; deliver
them as *interview answers*, not lectures — 60–120 seconds each.

**Requirements (C1):** "The on-sale spike is half the boss. The other half
arrives *after* sell-out: failing requests with nothing pacing them — we
measured 643 failing grabs per second taking a bystander who changed nothing
from 19ms to 965ms. Design for the crowd that stays. And consistency over
availability for inventory isn't a preference — it's the axis every later
decision rotated on."

**Estimation (C2, C3, C4):** "Fifteen gigabytes and four writes a second —
and it still fell over five different ways. Capacity was never the problem;
coordination was. And the napkin needs two lines the textbook version
doesn't have: *chattiness* — a checkout is nineteen conversations with the
database, so every millisecond of distance is a ×19 — and *residency* —
latency times arrival rate is connections held, which is how +300ms of pure
distance starved a healthy pool into 1% hard failures. Budget: 116ms at
baseline, 100 of it the gateway's; 121 at the end, and I can name every
millisecond of the difference." *(Show the stacked-bar budget one last time,
S0 and final side by side.)*

**API (C5, C6, C7):** "Cursor pagination — offset lost or duplicated events
three runs out of three while the catalog moved. Idempotency keys, with the
key claimed *inside* the claim transaction — `ON CONFLICT DO NOTHING` on the
key row — because claiming it outside just moves the race; that word cost
45,600 for a 22,800 intent. And the synchronous checkout held, at a price we
measured: the gateway's p99 is our p99 *verbatim* — a 2-second brownout
became 2,535 customer-visible 502s, every one reconciled to the cent by the
second clock. The async door deletes eighteen of the nineteen round trips;
we priced it and kept the debt on the books, on purpose."

**Data model (C8):** "Geometry belongs to the venue; events reference a
template. Two events at one venue had been quietly contradicting each other's
copy of the same room. And the deeper rule: the aggregate you choose is the
lock everyone waits on — modeled as one document, every sale serializes
behind it: 58× on this exact schema."

**High-level design (C9, C11, C12, C13):** rebuild the D1 diagram at speed,
but every box now carries its clause: "app tier ×N — stateless *because we
tested it*: one login plus round-robin was exactly 10×200/10×401 until
sessions left the process. Replica — a copy of the *past*; reads route by
proof, not hope: the write hands back its WAL position and the replica serves
only if replay has passed it — 0 stale in 1,000 under 5 seconds of lag.
Redis — cache-aside with four clauses: invalidate post-commit from *every*
writer including the background sweeper; single-flight the misses, 64 loads
became 2; jitter the TTLs; and floor-gate every refill with the write's WAL
position, because our correct invalidation plus our correct routing re-cached
the past for 32.6 seconds. Queue — no: an *outbox*. The fact and the
intent-to-tell commit in one transaction; a worker owns delivery,
at-least-once, consumer dedup. And the dashed box —" *(beat)* "— the dashed
box is not dashed anymore. RED per route, depth-and-age per queue, one
correlation id crossing the async boundary, 1.5ms of overhead, and the 3 AM
question answered in 0.6 seconds."

**Deep dives, rapid (C10, C14, C15, C16):** "One seat, one winner: unique
constraint as the backstop, losers get a clean 409 — but the *count-shaped*
invariant, standing capacity, is invisible to any constraint: write skew.
That one needs a serialized decision point — an ordered row lock. Two
anomalies, two minimum mechanisms, zero SERIALIZABLE: same correctness,
2,047 fewer aborts. Scaling: 1→2 replicas took spike failures from 4.6% to
zero; 4@800 was *worse* than 2@800 — past the shared bottleneck, replicas
subtract; then it's admission control's turn. Tenancy: I had the two halves
swapped — the per-tenant rate budget is what restores the bystander
(965→42ms, 41,044 shed and the shedding cost the innocent nothing); the
private database answers *existence* — compliance, blast radius, restore
SLAs. Ask which problem the tenant actually has: their load, or their
existence. And failover —" *(beat)* "— C16 is still unaudited. We never
drilled it. I know exactly what I don't know, and it's written on the doors
list. That sentence is also an interview answer."

## Part 3 — The ledger ceremony (8–10 min)

`docs/interview/claims.md` on screen, final state: every row struck through
with its verdict — 2 SURVIVED, 12 SCARRED, 2 DEMOLISHED, 1 NEVER AUDITED
(and say out loud that the scars outnumber everything: *the interview answer
is mostly right; the money is in the load-bearing words*). Then the
"claims nobody made" section gets its resolution — delivered as the seniority
move it is:

> "Three of the most expensive subsystems had no claim because the interview
> never asks. In a real loop, volunteer them — one sentence each; it is the
> strongest seniority signal there is: *'I'd want RED metrics per route and
> depth-and-age on every queue before launch'* (S6). *'Schema changes ship
> expand-migrate-contract; we backfilled a million rows online in 78 seconds
> with zero failed requests'* (S7). *'Anything PENDING is unresolved money;
> a second clock expires the stale and reconciles the unknown against the
> gateway's own ledger'* (S5)."

Close the part on the D1 diagram with the sixteen evidence tags now colored
— green / amber / red / grey — the course's map, completed.

## Part 4 — The harvest (30–40 min)

The conversion layer: everything the student *felt*, made legible for a
45-minute room.

### 4a — The naming pass (8–10 min)

Walk `docs/patterns.md` — "what you built has names; here are your
flashcards, with receipts." Skeleton (full doc is the artifact; ~25 rows):

| You built | The literature calls it | Lives at | The receipt |
|---|---|---|---|
| key claimed inside the claim txn | idempotency keys (Stripe-style) | `idempotency/`, S4 | 45,600→22,800; 16 threads, 1 booking |
| fact + intent in one txn | transactional outbox | V7, `background/`, S5 | sink dead → p95 123.7ms, zero lost |
| sweeper + reconciler | the second clock / saga compensation | S5 | unheard charge settled from the PSP's ledger |
| WAL-position token | read-your-writes consistency | `db/ReadRouter`, S9 | 0/1,000 stale under 5s lag |
| serialized response cache + 4 clauses | cache-aside (+ single-flight, floor-gated fills) | `cache/`, S10 | 477× reads, 64→2 herd, 32.6s→0.4s |
| per-tenant token bucket, shed never queue | rate limiting / load shedding | `tenancy/`, S11 | 41,044 shed @571/s, bystander restored |
| latency × rate = connections held | **Little's Law** (S8's pool math, formally) | S8, S12 | `active=10, waiting=42` at +300ms |
| expand → migrate → contract | online schema migration | V9/V10, S7 | 1M rows in 78s, 0 failed requests |
| tenant→datasource routing | sharding by tenant key | S11 | extraction runbook + rollback trap |
| ordered row lock on the section | pessimistic locking at the decision point | S2 | write skew closed, 0 aborts |

Beat to land: **Little's Law gets named here, not at S8** — "you've been
using it since the pool-math station; now you know what to call it in the
room."

### 4b — Napkin 2.0 (5–6 min)

`docs/interview/napkin2.md` — the Act 1 napkin plus the lines physics added,
shown as a literal diff (green additions):

```
+ CHATTINESS:  round trips per operation. Checkout = 19.
+              distance × chattiness = user-felt latency.
+ RESIDENCY:   latency × arrival rate = resources HELD (Little's Law).
+              every shared budget (pool, bulkhead) fails by residency
+              before it fails by rate — or the reverse; measure which.
+ CARDINALITY: labels are a budget; per-tenant histograms don't fit it.
+ BLAST RADIUS: for every shared thing, ask what one tenant's worst
+              day does to the others' p99. (Measured answer: 52×.)
```

"The interview napkin computes load. The senior napkin computes *what the
load holds onto*."

### 4c — The canon transfer (15–20 min)

`docs/interview/crosswalk.md` on screen, then answer four classics rapid-fire
(3–5 min each), each as: the question → which stations already answered it →
the 90-second answer skeleton in the new voice → the one number to cite.

- **Design a rate limiter** → S11. Token bucket vs bulkhead is the whole
  answer; cite "we measured a concurrency cap shedding 4 of a 592/s storm —
  caps bound residency, rate limits bound storms." Shed, never queue;
  Retry-After; per-process vs distributed budgets as the follow-up door.
- **Design a payment system** → S4+S5+S8. Timeout = unknown outcome; keys
  claimed inside the transaction; outbox for events; reconciliation against
  the processor's ledger; cite the 2,535-502s-zero-lost-money brownout.
- **Design hotel/seat reservation** → S2+S5. Constraint for identity-shaped
  invariants, lock for count-shaped ones; holds with TTL + sweeper; cite the
  write-skew distinction — most candidates don't know their invariant has a
  *shape*.
- **Design a news feed (read path)** → S9+S10. Replica + cache + "who is
  allowed to notice staleness"; RYW for the author's own posts; cite
  477×/99.8% and the 32.6s composition trap as the thing that separates you.
- *(Mention, don't perform:)* "Design Ticketmaster" is the whole course —
  that answer is Act 1 → Act 3 itself, and the free-preview trailer.

Coverage honesty (30s): the crosswalk table's last column marks what the
course does NOT teach — crawler frontiers, feed ranking, ML serving, true
consensus — each with a one-line pointer. "Last course you'll ever need"
means you can *derive and verify*, not that you've seen everything.

### 4d — The procedure (5 min)

The interview loop, mapped to what the student now owns: requirements = rank
the axes and say the inventory sentence · estimation = napkin 2.0 (load,
chattiness, residency) · API = contracts that fail loudly · design = draw D1
and *test statelessness out loud* · deep dives = pick the box you have scars
in and steer there · tradeoffs = the discriminating questions ("is this data
contested?", "load or existence?", "who is allowed to notice staleness?") ·
close = volunteer the unasked three. "You don't survive the loop anymore.
You *drive* it."

## Part 5 — The send-off (5–6 min)

- The gauntlet, run one last time on camera — 19 green lines, no montage,
  let it scroll. "Every attack this system ever survived, still bouncing off."
- The two rituals named as habits to steal: **keep a golden profile** (your
  baseline is a promise to your future self — S0's file became an *input to a
  command* twelve stations later), and **keep a ledger** (claims, ADRs,
  scoreboards — decisions with evidence attached, so the next engineer
  re-reads instead of re-litigating).
- The identity close, second person, the course's last lines: "Twenty hours
  ago you drew this diagram and it would have passed. Now you know what every
  box costs, which words in your answer are load-bearing, and how to find out
  when you don't. That was never an interview skill. It just happens to win
  interviews."
- Final frame: Act 1's D1 diagram and the verdict-colored D1, side by side.
  Cut to black on the four numbers, one last time — now labeled.

---

## Diagram & edit specifications

- **D1-final:** the Act 1 architecture diagram with claim tags recolored —
  green (survived), amber (scarred), red (demolished), grey (unaudited).
  Build both states in the same tool so the Part 3 transition is a single
  color morph, not a redraw.
- **Side-by-side grammar (Part 2):** Act 1 clip letterboxed top-left with a
  "then" tag and the claim number; new answer full-frame. Never split-screen
  the audio — one voice at a time.
- **The budget bar (Part 2, estimation):** S0's stacked bar (100+16) morphing
  into the final one (100+21.5) — the ×1.05 made visual.
- **Napkin 2.0 (4b):** rendered as a literal green-line diff over the Act 1
  napkin sheet — same monospace layout, additions only.
- **D6 callback:** re-show the corrected multi-region slide ("+1 RTT" struck,
  "×19" in red) for exactly two seconds during the C4 answer. No comment —
  the audience has seen it earned at S12.

## Instructor notes

- **Respect is the engine.** If any Act 3 line lands as "past-me was an
  idiot," re-record it. The audience *is* past-you; the promise is that scars
  are acquirable, not that they should be ashamed of the clean answer.
- **The Part 2 answers are the marketing.** Each is a self-contained 60–120s
  clip of a senior answering a classic question with receipts — cut them as
  standalone shorts; they are the funnel for the whole course.
- **Do not re-teach.** Every number in Act 3 was earned on camera already;
  cite, never re-derive. If a segment needs re-derivation, it's a station
  problem, not an Act 3 problem — momentum is the act's whole texture.
- **Keep C16 grey.** The temptation will be to quietly drill failover before
  recording so the board is all green. Don't. The grey row does more work
  for the course's credibility than a nineteenth green one would.
- **Record fresh, intercut later:** the Act 3 takes must not sound like
  reactions to the Act 1 clips — they're the new answer, whole on their own.
  The edit creates the dialogue; the performance shouldn't.
- **Artifacts before camera:** patterns.md, napkin2.md, crosswalk.md, and the
  final claims.md must exist and be final before recording — Act 3 *shows*
  ledgers, it never writes them live (that texture belongs to the stations).
