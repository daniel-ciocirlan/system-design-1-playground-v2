# S2 feedback (live dry-run, closed 2026-07-27)

## Verdict (Daniel, incorporated into s2.md)

- The station teaches its ideas well even for a student without the answers
  (Daniel deliberately role-played one; predictions + ladder grading carried
  the engagement).
- **Live-coding is the right format for S2** (opposite call from S1): commit A
  is small enough to write on camera. Caveat: pre-teach the two unfamiliar
  APIs in the flow (JDBI two-arg `inTransaction`; SQLSTATE via the cause
  chain) rather than letting them stall the typing. The three expected
  student bugs are documented in the s2.md crib note (catch-inside-txn misses
  commit-time 40001; unwrap loop NPEs on business exceptions; wrapping the
  passthrough exception → ErrorMapper 500s).
- **Missing layer: diagrams** — RR flow, SERIALIZABLE flow, contention/lock
  behavior; plus explicit on-screen marking of the system-design lessons
  (§9's four sentences as title cards). Visual plan D1–D5 added to s2.md.

## Defects found live

- s2.md's "two commits (A observability, B fixes)" structure does not exist
  in git history — the s2 tag is one squashed commit (`222458f`). Either
  re-split or reword; dry-run resolution: the student WRITES commit A
  (validated, works well).
- On-camera crib sheet was missing (commands scattered) — added to s2.md.

## Dry-run numbers (calibration)

Burst: 4 owners / $1,040 for seat 2773 (ref: 10 / $2,600). Standing: 86 into
73 (+13), RR rung +17. Crowd 30s: 1,432 created @48/s, 405 double-sold, 514
excess (~36% phantom; ref: 61%). Fixed: 0 anomalies, all tests green.
