# ADR template — how decisions are recorded here

An ADR is a **decision with its evidence attached**, written for the engineer
who inherits the system after you. Everything in this codebase that was decided
rather than defaulted deserves one paragraph of this shape. The worked example
is [`0001-tenant-isolation.md`](0001-tenant-isolation.md) — read it once before
writing your first.

House rules, learned the hard way across S0–S11:

- **Numbers, not adjectives.** "Bystander p99 degraded 52×" survives a review;
  "significant interference" does not. If you haven't measured it, say so —
  an honest "unmeasured" beats a confident guess.
- **The decision is a list of commitments**, each one falsifiable. "We will
  shed, never queue" can be checked against the code; "we take scalability
  seriously" cannot.
- **Cost the options you rejected** in the same table as the one you chose.
  A decision without a priced alternative is a preference.
- **Find the discriminating question** — the single question whose answer
  flips the decision. If you can't state it, you don't understand the
  trade-off yet; you have a favorite, not a decision.
- **Name the doors you didn't open.** The next engineer needs to know what you
  saw and declined, or they'll re-litigate it from scratch — or worse, assume
  you never saw it.

---

```markdown
# ADR NNNN — <the decision, stated as the decision, not the topic>

**Status:** proposed | accepted (<station/date>) | superseded by NNNN
**Owners:** <team> · **Evidence:** <where the numbers were captured>

## Context

What is true, with measurements. The forces in play. What broke or would
break. Two paragraphs maximum — context is the trailer, not the movie.

## Decision

1. Numbered, falsifiable commitments.
2. Each names the mechanism that enforces it (a table, a config key, a check).
3. Include what stays the SAME — the default you are deliberately keeping.

## The measured cost table

| | Option kept | Option rejected A | Option rejected B |
|---|---|---|---|
| <axis that matters> | ... | ... | ... |
| cost / effort / blast radius / ops burden | ... | ... | ... |

## The discriminating question

The one question whose answer flips this decision — and how to tell which
answer applies to a given situation.

## Doors deliberately not opened

The designs you saw, understood, and declined — one line each on why not now
and what would change your mind.
```

---

## Your turn — the S12 exercise

Before reading [`0002-multi-region.md`](0002-multi-region.md), write your own:

> **MEGACORP's fans are in Tokyo. The primary is in Virginia. Decide what
> "going global" means for this system — and what it must never mean.**

Use the template above and the S12 lab as your evidence
(`labs/s12/wan.sh` + the rung table in `stations/s12.md`). Your ADR must take
a position on three axes, and every axis has machinery in this repo to cite:

- **Latency** — the write path crosses the ocean how many times per booking?
  (Measure it: one booking at `wan.sh 0` vs `wan.sh 150`.) Which reads are
  already local, and why? (S9 replica, S10 cache.)
- **Residency** — if Japanese law says Japanese customer data stays in Japan,
  which of S11's three isolation models is actually a *region placement* tool
  in disguise?
- **Consistency cost** — if you put a second *writer* in Tokyo, what happens
  to the last seat of a hot event? (You solved this exact problem in S2 —
  what did the fix assume that a second region breaks?)

Then read the reference ADR and diff the two: every disagreement is either a
mistake in yours, a mistake in ours, or a difference in assumed requirements —
figuring out **which** is the entire skill this course was about.
