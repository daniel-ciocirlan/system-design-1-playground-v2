# S1 dry-run transcript — teacher walkthrough + Daniel's responses

Station: S1 — The Shape of the Data. Student starts on the s0 tag, app running,
catalog seeded, baseline recorded. (Restarted clean on 2026-07-24.)

---

## Exchange 1 — the requirement (three symptoms, no diagnosis)

**Teacher:** Three asks, product-shaped, "normalization" never spoken:
operations ("we re-enter the Riverside Arena map per show and it comes out
different — define the hall once?"), a partner ("we just want counts per
section, why is the payload huge?"), ourselves (availability is the slowest
endpoint and we don't know why). Question: what single fact about the data
model are all three complaining about? Hint: where does a venue live in V1?

**Daniel:** "the venue needs to be an entity because right now it's a string,
and running different seat maps for different events for the same venue might
disagree"

## Exchange 2 — the break: the drift query

**Teacher:** Entity-vs-value rule pinned: **"when copies of a value start
needing to agree with each other, it was an entity all along."** Handed the
drift query inline (clone at s0 has no labs/s1).

**Daniel's result:** all 12 venues contradict themselves — and
`disagreeing_geometries = events_at_venue` on EVERY row: not one venue has two
agreeing events; 45 events = 45 private realities. Lakeview Dome 840–1,952.
On-camera line minted: "How many seats does Lakeview Dome have? Our database
has four answers." The drift query = operations' bug report, in SQL.

## Exchange 3 — the constraint question

**Daniel:** "it's not possible to write a constraint spanning events and seats
such that the join has to agree. we need to make the venue a proper table."

**Teacher:** Precise impossibility: a CHECK sees one row of one table; the
invariant spans events×seats. Deeper: no row IS the venue — truth has no home.
Fix = entity home → contradiction **unrepresentable** (callback to
chk_sections_kind_shape). Ranking: *unrepresentable beats checked, checked
beats hoped.*

## Exchange 4 — three question cards on shape A + predict-first

**Teacher:** Q1 "is seat X free" (booking path) / Q2 "whole map" (slowest
endpoint) / Q3 "counts per section" (partner). Handed s0-schema race queries,
\timing on. Vocabulary fix pre-taught this time: normalized = every fact
stored once (not "tables have IDs"); `seats.event_id` comment = a derivable
fact stored twice for speed, keepers named — today is that pattern at scale.

**Daniel's numbers:** Q1: 1 row, 0.3ms · Q2: 1,162 rows, 3.6ms · Q3: 5 rows,
2.2ms. Prediction: Q2 worst; proposed a flattened single-table seat map
(event_id, venue_id, section_id, section_type, seat_id nullable for standing)
— "massive tradeoffs… but if q2 is the only one that matters, it makes sense
to store the whole map in a single table."

## Exchange 5 — shapes B & C handed out

**Teacher:** Credited the materialized pre-join; pushed the logic further —
if Q2 is all that matters, why 1,162 rows? One row: the map as ONE JSONB doc
per event (shape B, = a document store built in Postgres for a fair race);
and for the partner, store the ANSWER: section_counts (shape C). Handed
s0-compatible build scripts + race queries. Asked for: Q2-on-doc time,
pg_column_size(doc), Q3-on-counts time, the Q1-on-counts attempt (write it
yourself), and read amplification for Q1-on-doc (bytes touched ÷ bytes of
answer — "the seat's status is one byte of information").

**Daniel:** Q2 on doc: 1.1ms (was 3.6) · Q1 on doc: 1.1ms (was 0.3 — worse) ·
Q3 on counts: 1.6ms (was 2.2) · Q1 on shape C: "impossible because it's an
aggregate, can't get single seat data." (pg_column_size misread as a timing —
still owed.)

## Exchange 6 — reading the race + the staleness trap

**Teacher:** Honest read: Q2's real gain exceeds the psql number (the
EventService fold evaporates); Q1-on-B got WORSE — whole doc detoasted for one
field; Q1-on-C is not slow but **illegal** — an aggregate is a lossy
projection; no index can recover discarded information. Then the trap
assignment: buy a seat in the storefront, ask all three shapes about it.

**Daniel:** "the materialized joins don't update. e.g. the shape B seat shows
available after I actually sold the seat." (Caught the copy lying, live.)

## Exchange 7 — THE sentence + contention lab handed out

**Teacher:** Named it phantom inventory (worst support ticket in the
business); B and C aren't just stale — *nothing is responsible for their
freshness*; A can't have the problem because it isn't a copy. Delivered the
course-hanging sentence: **"Every read optimization is a copy of the data in
a different shape — and every copy raises the same question: who keeps it
true, and how stale may it be?"** — explicitly NOT answered today (future
chapters). DDD: projections/read models; write model owns truth; payments =
append-only fact log since S0.

Then the pgbench duel (predict-first: ratio? 2×? 10×?): 16 sellers on random
normalized rows vs 16 on the ONE document row. Commands adapted for the
student clone (git show from s1 tag, docker compose cp, adjust \set sid
range). Asked for: prediction, both tps + avg latencies, n_dead_tup corpse
count, and the still-owed pg_column_size number.

**Daniel's duel results:** normalized **13,752 tps @ 1.16ms** vs document
**930 tps @ 17.2ms** — a **15× collapse** on his machine (reference machine:
58×). Dead tuples: 2,434. pg_column_size(doc): **9,347 bytes** → read
amplification ≈ **9,000×** for the 1-byte Q1 answer.

## Exchange 8 — reading the duel + the decision

**Teacher's read-out:** the 17ms is queueing, not compute — 16 sellers, one
row lock, 15 waiting; "you chose your locks when you chose your layout."
MVCC bill: ~9,314 sales × ~9KB rewritten ≈ 85MB of garbage in 10s (Postgres-
specific mechanics, transferable principle: aggregate boundary = concurrency
boundary). Shape B portrait: Q2 3× faster, the 10:00 on-sale 15× slower, and
it lies about sold seats — the hot event is the document's *pathological*
case. DDD: size aggregates by write contention, not read convenience.
Show-only beat: Mongo one-doc write lock; Cassandra ALLOW FILTERING —
"storage layout IS your query language."

**Daniel's mini-ADR:** (1) N:1 browse:book; Q1 crucial for purchase, Q2 for
browsing. (2) "venue shapes unique + never any stale data anywhere."
(3) Argued FOR shape B: worth Q1 15× slower / Q2 3× faster if browse:book
> 5:1 — "assuming 10:1, it's worth it." (4) C for partner stats, B for map,
"but the data needs to be up to date."

**Teacher's review (the teachable bits):**
- #3 optimizes a weighted average of latencies — wrong objective function.
  The duel measured WRITES: on B every sale serializes per event; the 15×
  collapse lands at the business's existential moment (on-sale), while Q2's
  2.5ms saving is invisible under customer network latency. Weights aren't
  "how often" but "what happens if this path degrades." Averages hide
  catastrophes (why we read p99s since S0). Also: who pays — browsers gain
  nothing perceptible; buyers queue at the moment money changes hands.
- #2 proves too much: "never stale anywhere" outlaws every copy the course
  will ever build. Correctness constraint = minimal + non-negotiable ("a seat
  must never sell twice"); staleness = a per-read-path BUDGET, priced later.
- #4 was right and IS the reversal conditions: B wins for map-shaped reads
  with rare/whole-aggregate writes (CMS, profile — or a browse-only COPY of
  availability, wink); C wins for fixed aggregates at scale. Verdict: write
  model stays normalized (A owns truth); B/C are projections that return when
  the freshness bill can be paid; venue becomes an entity regardless.

## Exchange 9 — template/instance: the classification quiz

**Teacher:** Introduced the template (physical building, exists once) vs
instance (what this show sells) split + the ten-second test: **"can two
events at the same venue legitimately disagree about this?"** Quiz posed:
classify row label / seat number / price tier / seat status / standing
capacity / section kind.

**Daniel:** (pending)

---

*Station closed 2026-07-24. Feedback in s1-feedback.md, incorporated into stations/s1.md. S2 continues in s2-dryrun.md.*
