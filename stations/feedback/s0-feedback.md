# S0 feedback (from the live dry-run, 2026-07-22)

**Verdict: lands well as the "familiarizing with the codebase" lesson.**

- **Timing:** works as a ~30-minute on-camera demo. Done slowly, hands-on, it
  took ~1 hour — so the chapter notes should tell students to budget about an
  hour for the follow-along (run the app, buy a ticket, schema read, request
  trace, decline demo, ops demos, tests, baseline).
- **Format (applies course-wide):** the step-by-step live walkthrough worked —
  teach one chunk → student runs/reads/answers → continue. Questions posed
  *before* revealing answers (checkout transaction layout, 409-not-a-failure,
  health-vs-ready prediction) are the engagement engine; keep them in the
  recording plan as explicit "pause and ask" beats.
- **Beats that landed in the dry-run:** reading the student's own log output
  back (minor units, correlationId, service-logs-after-commit); the
  check-in-same-txn-as-write correction on the checkout design question; the
  decline forensics (FAILED booking keeps no lines but stays as evidence);
  shutdown = construction reversed; the budget read on the student's own
  numbers; login/PBKDF2 as the one CPU-bound path explaining cross-machine
  divergence; "contention needs focus, not volume" for the zero 409s.

**To incorporate into stations/s0.md:** add the ~30min demo / ~1h follow-along
timing note; keep the pause-and-ask beats explicit in the segment list.
