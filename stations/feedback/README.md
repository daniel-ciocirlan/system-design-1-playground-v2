# Station walkthrough feedback

Process: the course is walked station by station (S0 → S12), taught live as it would
be on camera. Daniel provides feedback per station; it is captured here as
`s<N>-feedback.md`, then incorporated into the corresponding `stations/s<N>.md`
recording plan.

Format feedback (applies to every station, from the S0 walkthrough):
- Walk the student step by step, live — do it, don't summarize the plan. One chunk
  at a time: teach → "your turn: run X, look at Y" → wait for the continue sign.
- Requirements are posed as questions first ("how would you do it? think") before
  options and the preferred solution are given.

Status:

| Station | Walked | Feedback captured | Incorporated |
|---|---|---|---|
| S0 | ✅ (s0-dryrun.md) | ✅ s0-feedback.md | ✅ into s0.md |
| S1 | ✅ (s1-dryrun.md) | ✅ s1-feedback.md | ✅ into s1.md |
| S2 | ✅ (s2-dryrun.md) | ✅ s2-feedback.md | ✅ into s2.md |
| S3 | ✅ (s3-dryrun.md) | ✅ s3-feedback.md | ✅ into s3.md |
| S4 | ✅ (s4-dryrun.md) | ✅ s4-feedback.md | pending |
| S5–S12 | pending | | |

Course-wide rules minted during the walkthroughs (apply to every station):
- **Never hand the student an inline multi-command bash blob.** More than one
  command ⇒ it needs a committed lab script that prints its own verdict. (S4)
- **Never ask for a number whose inputs are not on screen.** (S4)
- **Prescribe the code, grade the decisions** — the student's sweat belongs on
  judgment, never on guessing an API. (S1, sharpened at S4)
- **Audit every lab for GNU-isms** (`date +%s%N` &c.) — students are on macOS. (S4)
- **Delegate the yak-shave, own the invariant**: hand environment failures to
  your AI agent (S3); never hand off invariant decisions (S4).
