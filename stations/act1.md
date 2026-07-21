# Act 1 — The Interview (recording plan)

**What this is:** the course now opens as a straight, full-quality system-design
interview: *"Design Ticketmaster."* No irony, no foreshadowing winks — this must
be genuinely competitive as standalone interview prep, because its later audit
only means something if the answer was *good*. The answer we give would pass a
strong loop. Then S0–S12 spend twenty hours opening its boxes.

**The framing sentence (say it in the first minute and never again until the
close):** "This answer will pass the interview. The rest of the course finds out
what it costs to be true."

**Where it sits:** before S0. S0's requirement-setting material moves here; S0
becomes "the inherited implementation of the design we just drew" and gets to
the baseline numbers faster.

**The co-authoring device (critical):** before every segment, the student is
told to answer first — pause card, 2–5 minutes, write it down. The claims
ledger must feel like *their* claims. They are not watching a candidate get
audited in Act 2; they are watching themselves.

**Production shape:** two sessions.
- **Session A (~65–75 min finished):** the interview proper — requirements,
  estimation, API, data model, high-level design. Interview-realistic pacing.
- **Session B (~55–65 min finished):** five deep dives + the close (the ledger
  read as a dare).

---

## The Claims Ledger (the artifact this act mints)

Student-facing file, created on camera during Act 1: `docs/interview/claims.md`.
Same DNA as SCOREBOARD and the registry: a table that Act 2 strikes through,
station by station. Every claim is worded exactly as a strong candidate would
say it — true-ish, fluent, incomplete. Three verdict types exist and all three
must occur: **SURVIVED** (the interview answer was right), **SURVIVED WITH A
SCAR** (right, but the load-bearing word was wrong), **DEMOLISHED**.

| # | The claim (as spoken in the interview) | Minted in | Audited by | Verdict (instructor preview — do NOT reveal in Act 1) |
|---|---|---|---|---|
| C1 | "The defining load is the on-sale spike. Handle minute one and the rest is easy." | A2 requirements | S8, **S11** | SCAR — S8 confirms the spike; S11 shows the *sold-out aftermath* is 52× harsher than the sale, because failing requests have nothing pacing them |
| C2 | "Ticketing is small data. Storage will never be the problem — contention is." | A3 estimation | S1, S2 | SURVIVED — one of the interview's genuinely great insights; S2 proves the contention half (664 double-sells in 30s) |
| C3 | "Booking budget: PSP ~100ms pinned + 150ms for us = p95 under 250ms." | A3 estimation | S0, S8 | SURVIVED — literally the threshold line in baseline.js; the decomposition discipline holds all course |
| C4 | "Cross-region writes just add one round-trip — 150ms of distance is 150ms of latency." | B5 deep dive | **S12** | DEMOLISHED — a checkout is ~19 round trips; +150ms is +2.9s, and at +300ms it's 1.07% hard failures. Off by a factor of nineteen, then off by a *category* |
| C5 | "Offset pagination on the catalog — standard, simple, fine." | A4 API | **S3** | DEMOLISHED — drifts 3/3 runs under inserts; cursor keyset replaces it |
| C6 | "Retries are safe: bookings take an Idempotency-Key." | A4 API | **S4** | SCAR — true only when the key is claimed *inside* the claim transaction; the interview sentence, implemented naively, charged 45,600 for a 22,800 intent |
| C7 | "Checkout is reserve → charge → confirm, synchronous. Simple and correct." | A4 API | S5, **S8** | SCAR — PENDING leaks seats (S5), and the sync charge makes the PSP's p99 *our* p99 verbatim (S8: a 2s brownout = 2,535 customer-visible 502s). Priced, kept, ledgered at S12 as accepted debt |
| C8 | "Each event owns its seat rows; seat state is a status column." | A5 data model | **S1** | SCAR — two events at one venue drift into contradicting copies of the same room; geometry becomes a venue-owned template |
| C9 | "The app tier is stateless, so we scale horizontally behind the load balancer." | A6 design | **S8** | SCAR — statelessness is a *test*, not a diagram property: the inherited system's in-memory sessions turn round-robin into 50% 401s (measured: 10×200/10×401 exactly) |
| C10 | "A unique constraint prevents selling the same seat twice." | B1 deep dive | **S2** | SCAR — perfect for seats, *powerless* for standing capacity: that invariant is count-shaped (write skew) and needs a serialized decision point. Two anomalies, two different minimum mechanisms |
| C11 | "Cache availability with a short TTL and invalidate on booking." | B3 deep dive | **S10** | SCAR — the sentence hides four mechanisms (post-commit ordering, *every* writer including the sweeper, single-flight, floor-gated fills); without the fourth, two *correct* layers re-cache the past for 32.6s |
| C12 | "Reads go to the replica, writes to the primary." | B3 deep dive | **S9** | SCAR — the buyer who just paid reads the past 20/20 times under lag; freshness must be routed by proof (WAL token), not hope |
| C13 | "Webhooks go on a queue so partners can't slow checkout." | A6 design | **S5** | SCAR — "on a queue" hides the dual-write problem; the fact and the intent-to-tell must commit in one transaction (outbox), and delivery is at-least-once + consumer dedup |
| C14 | "If the drop gets hotter, add more app servers." | B4 deep dive | **S8** | SCAR — below saturation replicas buy nothing; past the shared bottleneck they *subtract* (the plateau inverts, measured 4@800 < 2@800) |
| C15 | "Per-tenant rate limits for fairness; a big tenant can get their own database." | B5 deep dive | **S11** | SCAR — both halves true, *swapped*: the budget is what restores the bystander (964.7→42.5ms); the private database answers *existence* (compliance, blast radius), not load — extraction moved 91,800 commits and B stayed drowned |
| C16 | "If the primary region fails we fail over to a replica." | B5 deep dive | — | **NEVER AUDITED** — stated honestly in the ledger: this course does not drill failover/DR. It stays a named door. One un-audited claim keeps the ledger honest |

**The claims nobody made (the ledger's last section — reveal at the close):**
the interview loop contains no section for: *how you know it's broken* (S6),
*how you change the schema on a running system* (S7), *who reconciles money
the gateway took but nobody heard about* (S5). Say it once, deadpan: "the
interview has no box for the thing that pages you." These become the
"unasked questions" rows, audited by the stations the loop never probes.

---

## SESSION A — the interview proper

### A1 — Cold open (3–4 min)

**Show:** black screen → the prompt, typed: *"Design a ticketing system for
high-demand events (concerts, sports). Users browse events, view seat maps,
and buy tickets. Handle a popular on-sale."* Then the two-act promise, once.
**Do:** tell the student to pause and spend 20 minutes on their own full
answer *now* — this is the single highest-leverage pause of the course.
**Hook planted:** flash four numbers with no context — `52×`, `45,600`,
`32.6s`, `×19` — "four of the things we're about to say are hiding these.
We'll meet all four."

### A2 — Requirements (12–15 min)

**Functional:** browse/search events · seat map with live availability ·
select seats or standing quantity · checkout with card · order history ·
partner/reseller API · organizer-side event management (named, deprioritized).
**Non-functional — do these as a candidate would, out loud:**
- **Consistency over availability for inventory** — "we'd rather show an error
  than sell a seat twice." (Write it big; the whole course is this sentence.)
- **The on-sale spike is the design load** (mint **C1**): sale opens 10:00,
  the crowd arrives in minute one.
- Latency: browsing snappy (<200ms), checkout can be slower but bounded.
- Durability of money: no lost payments, ever.
**Out of scope (say it):** dynamic pricing, fraud, seat recommendations,
search ranking.
**Teaching beat (30s, the only one):** requirements are *rankings*, not lists
— the candidate who says "consistency over availability, for this data" has
already passed half the interview.

### A3 — Estimation (18–22 min) — the napkin

Full napkin on camera, committed to `docs/interview/napkin.md`. Numbers:

```
Scale assumptions (national ticketing platform)
  50M registered users · 5,000 events on sale · hot drop: 2,500 tickets

The hot drop (the number that shapes everything):
  100,000 interested fans, sale at 10:00
  60% arrive in the first minute  →  ~1,000 arrivals/s at the door
  each fan polls availability 3–5×/min while deciding
                                  →  5,000–8,000 reads/s ON ONE EVENT's map
  tickets that can possibly sell: 2,500 total, over ~10 minutes
                                  →  sustained WRITE rate: ~4/s. Four.

Read:write ratio on the hot event  ≈ 1,000 : 1
Storage: 5,000 events × ~20k seats × ~150B ≈ 15 GB   → one box, forever
Bookings: low millions/yr × ~500B               → noise
Sessions/users: 50M × ~200B ≈ 10 GB             → noise
```

**The taught insight (this segment's design-review line):** "Ticketing
*inverts* the usual interview shape: tiny data, tiny sustained write rate —
and one brutal moment of coordination. Sharding solves nothing here; every
fan wants the SAME rows." (Mint **C2**.)

**Latency budget:** PSP 100–300ms is pinned and not ours; budget = gateway +
our work; target p95 < 250ms (mint **C3**). Show the decomposition as a
stacked bar — this exact bar returns in S0 and again at the S12 ritual.

**The lab bridge (60s, honest):** "Act 2 runs at lab scale — a 2,535-ticket
drop, 800/s spike, one host. The ratios that matter are scale-free:
per-key contention, per-connection residency, per-round-trip chattiness.
Where scale changes the *kind* of problem, we'll say so."

### A4 — API design (12–15 min)

On screen as a clean surface (matches the real system's shape, candidate-style):

```
POST /auth/login
GET  /events?page=0&size=20                 ← mint C5 (offset, "fine")
GET  /events/{id}
GET  /events/{id}/availability
POST /events/{id}/bookings                  ← Idempotency-Key header; mint C6
POST /events/{id}/holds  ·  POST /holds/{id}/confirm   (reservation w/ TTL)
GET  /me/bookings
partner webhooks: booking.created (signed)  ← mint C13's API half
```

Error semantics: 409 for lost races, 402 for declines, structured error body.
**Checkout flow — draw Diagram D2 (sequence) live:** reserve → charge →
confirm, synchronous (mint **C7**): "simple, and the charge only happens
after we hold the seat — correct." *(It is. Ish.)*
**Teaching beat:** "an API is a promise to people you'll never meet" — one
sentence, no more; S3 does the rest.

### A5 — Data model (8–10 min)

Draw Diagram D3 (ER, candidate version): CUSTOMER, EVENT, SEAT (event_id,
status), BOOKING, BOOKING_SEAT, PAYMENT, PARTNER. Venue as a column on
EVENT. Seats belong to events (mint **C8**). Prices on a tier table.
Money as integer minor units — say why in one sentence (the only Act 1 claim
that survives the entire course untouched; let it).

### A6 — High-level design (25–30 min) — the diagram build-up

Build Diagram D1 incrementally, one component per beat, each with its
one-sentence interview justification. **Build order matters** — it is the
claim-minting order:

1. Client → app → Postgres (the trivial core)
2. **+ LB, app ×N** — "stateless app tier, scale horizontally" (mint **C9**)
3. **+ read replica** — "reads there, writes here" (mint **C12**)
4. **+ Redis** — "cache the hot availability map, short TTL, invalidate on
   booking" (mint **C11**)
5. **+ queue & worker** — "webhooks async so partners never slow checkout"
   (mint **C13**)
6. **+ PSP** (external, pinned latency) · **+ CDN** for static (one sentence)
7. Observability drawn as a *dashed afterthought box* — literally draw it
   dashed, label it "metrics/logs (of course)". Do not comment. This dashed
   box is the S6 cold open.

Close Session A with the finished diagram held for 10 seconds. It should look
*exactly* like every system-design-course diagram the student has ever seen.
That's the point.

---

## SESSION B — deep dives + the close

Each deep dive: interviewer question (title card) → strong candidate answer
(2–3 options, tradeoffs, a pick) → claims minted. 10–12 min each.

### B1 — "How do you not sell the same seat twice?"

The candidate names the ladder like a pro: optimistic (version column) vs
pessimistic (`SELECT FOR UPDATE`) vs **constraint as backstop** (unique index
on booking_seats.seat_id) vs SERIALIZABLE ("correct but retry storms").
Pick: constraint + short transactions. Mint **C10**. Standing GA sections:
"same thing, a capacity check in the transaction." *(Say it exactly that
casually. S2's write-skew doctors are waiting.)*

### B2 — "The user's card got charged but they saw an error. Now what?"

Timeout taxonomy (before/during/after the charge), Idempotency-Key semantics
(replay stored response), reconciliation named in one sentence ("a job
compares our records with the PSP's"). Re-affirm **C6**, **C7**. This is the
strongest genuine interview teaching of Act 1 — "a timeout is an unknown
outcome, not a failure" — deliver it fully; S4/S5 will still find the 45,600.

### B3 — "10:00 hits. 8,000 reads/s on one seat map. Go."

Cache-aside on the availability response, TTL 20–30s, invalidate on booking
(re-affirm **C11**); replica for the browse fleet (re-affirm **C12**);
"stale-ish availability is fine — booking is where truth lives." *(A genuinely
good sentence — S9 will locate its one exception: the buyer who just paid.)*

### B4 — "It's still melting. Scale it."

Horizontal app scaling + autoscaling (mint **C14**), then the honest ceiling:
"eventually the database serializes the hot rows — then it's admission
control: a virtual waiting room, like the real Ticketmaster uses." Waiting
room NAMED with a real citation (queue-it / Ticketmaster's Verified Fan
queue press coverage) — it stays a door all course; S8 measures the plateau
that motivates it.

### B5 — "A whale tenant wants guarantees. And Tokyo wants low latency."

Tenancy: per-tenant rate limits + "big tenants can get a dedicated database"
(mint **C15**). Multi-region: "replicas per region for reads; writes go home;
cross-region writes just eat one RTT" (mint **C4**); failover mention (mint
**C16**). Active-active refused *for the right reason even in Act 1* ("two
regions selling the same seat needs coordination") — the candidate is smart;
they're just off by 19× on the arithmetic they didn't check.

### B6 — The close: reading the ledger as a dare (8–10 min)

Show `docs/interview/claims.md` complete. Read C1–C16 aloud, fast. Then:

> "Every one of these would score well. Now the confession: **three of them
> are hiding the four numbers from the cold open.** One is wrong by a factor
> of nineteen. Several are true — but the word doing the load-bearing is not
> the word you think. And three of the most expensive problems in this system
> have no claim at all, because the interview never asks about them.
> Freeze your answers. Starting now, we build this design for real —
> and reality grades both of us."

Final shot: the D1 diagram again — with the sixteen claim numbers pinned to
their boxes like evidence tags. That image is the course's map; it returns at
every station open.

---

## Diagram specifications (mermaid drafts — restyle for slides)

**D1 — High-level architecture** (built incrementally in A6; final state):

```mermaid
flowchart LR
    U[fans] --> CDN[CDN static] --> LB
    U --> LB[load balancer]
    P[partners] --> LB
    LB --> A1[app] & A2[app] & A3[app ×N stateless C9]
    A1 & A2 & A3 --> PG[(Postgres primary C10)]
    A1 & A2 & A3 -.reads C12.-> RR[(read replica)]
    PG -.WAL.-> RR
    A1 & A2 & A3 <-->|C11 TTL cache| R[(Redis)]
    A1 & A2 & A3 --> Q[[queue C13]] --> W[worker] --> PW[partner webhooks]
    A1 --> PSP[payment gateway 100ms pinned C3/C7]
    OBS[metrics · logs]:::dashed
    classDef dashed stroke-dasharray: 6 4,fill:none
```

**D2 — Checkout sequence** (A4; the naive three-step, drawn proudly):

```mermaid
sequenceDiagram
    participant C as client
    participant A as app
    participant DB as Postgres
    participant G as PSP
    C->>A: POST /bookings (Idempotency-Key)  %% C6
    A->>DB: txn1: claim seats, booking PENDING
    A->>G: charge (sync, ~100ms)             %% C7
    G-->>A: approved
    A->>DB: txn2: booking CONFIRMED
    A-->>C: 201 + confirmation
    A--)C: webhook via queue (async)          %% C13
```

**D3 — Data model, candidate version** (A5):

```mermaid
erDiagram
    CUSTOMER ||--o{ BOOKING : places
    EVENT ||--o{ SEAT : "owns (C8)"
    EVENT ||--o{ PRICING_TIER : has
    SEAT }o--|| PRICING_TIER : priced_by
    BOOKING ||--o{ BOOKING_SEAT : contains
    BOOKING_SEAT }o--|| SEAT : "unique(seat) C10"
    BOOKING ||--o| PAYMENT : charged_by
    PARTNER ||--o{ BOOKING : "resells (API)"
    EVENT {
        string venue_name "just a column (C8)"
    }
```

**D4 — The napkin** (A3): not mermaid — a plain monospace sheet, hand-built
line by line on camera (the code block above is the layout). Keep the
"~4 writes/s. Four." line as its own beat.

**D5 — The spike shape** (A3/B4): a simple arrivals-vs-time curve, 100k fans
compressed into minute one, capacity line drawn far below the peak — the
visual argument for admission control. Any charting tool; no live data.

**D6 — Multi-region sketch** (B5): two boxes ("Tokyo", "Virginia"),
replica+cache in both, writes arrow crossing the ocean labeled "+1 RTT (C4)".
Draw the label confidently. S12 corrects it to "×19" in red — same slide,
one edit, the course's single best image.

---

## Instructor notes

- **Steelman, never strawman.** Act 1's candidate is *good* — every claim is
  what a passing senior candidate actually says. If the answer is weak, Act 2
  is bullying; if it's strong, Act 2 is revelation. When in doubt, make the
  claim *more* competent.
- **No winking.** Except the cold-open numbers and the B6 dare, Act 1 plays
  it completely straight. The dashed observability box gets no comment. The
  audience that came for interview prep must feel *served*, not set up.
- **Claim wording is load-bearing.** Each C-row's exact phrasing is what the
  station audits — record them verbatim, they go on the station title cards.
- **Scale honesty lives in one place** (the A3 lab bridge) — don't re-apologize
  for lab scale at every station; it's been handled.
- **Do not build anything.** Act 1 changes no code, adds only
  `docs/interview/` (claims.md, napkin.md, diagrams). The repo the student
  clones at S0 is the same repo; the interview artifacts are the map layer.
- **Act 3 callback (record the hook now):** keep the Session A/B raw takes —
  the "second interview" module replays excerpts side-by-side with the
  post-course answers. Same prompt, same person, twenty hours apart.
