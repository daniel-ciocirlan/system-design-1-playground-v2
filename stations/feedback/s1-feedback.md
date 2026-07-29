# S1 feedback (live dry-run, closed 2026-07-24)

## Verdict (Daniel, incorporated into s1.md)

- Correctness lessons landed; the three-questions device is a strong lead. But
  the station sits heavily on SQL and is hard to track — needs a **persistent
  visual anchor**: a 3×3 scorecard (shapes × questions) on screen, filled cell
  by cell as each measurement lands.
- **Hands-on decision:** V2 + code changes are show-and-walk, not live-typed.
  Cooking-show format: live-code the venues table + one repo method, jump-cut
  to the full diff walked in commit order with predict-first beats. Full
  replication demoted to structured homework: spec = §8 order, answer key =
  `git diff s0 s1`, referee = the test suite (golden test included). The
  `findByIdsWithPrice` gotcha is NOT pre-announced to homework students — the
  red test should find them. Principle: put the sweat where the judgment is —
  students own decisions on camera, typing off camera.
- **Timing:** longest station of the dry-run; keep §3–§4 brisk (the s1.md
  engagement-trough warning is confirmed).
- **Small fixes:** seed summary should print the physical/sellable reuse ratio
  (13,980 / 54,810 — took a manual query); state the pgbench duel as an
  order-of-magnitude expectation (58× reference machine, 15× on Daniel's
  laptop), not a fixed number.
- Daniel's dry-run numbers, for calibration: duel 13,752 vs 930 tps;
  pg_column_size 9,347; event_detail p95 2.76 → 4.61ms (+67%); reuse ratio
  13,980/54,810 (matches reference exactly — deterministic seed).

## ⚠ Defect: the three-shapes lab files target the wrong schema

`labs/s1/10_document_model.sql`, `20_counts_model.sql`, and `30_questions.sql`
(as shipped at the s1 tag) are written against the **post-change s1 schema** —
they join `venue_sections`, `venue_seat_id`, `venue_rows`, none of which exist
yet when the lab is supposed to run. But s1.md §3–§4 and the student
replication instructions both run the shapes lab **on the s0 state**, *before*
the decision and the change — that ordering is the pedagogy (measure → decide
→ build). As shipped, students hit "relation venue_sections does not exist" at
step 3.

**Fix:** rewrite the three lab files against the s0 schema
(`sections → seat_rows → seats`), since pre-change is where they run. The
s0-compatible versions used in this dry-run are in `s1-dryrun.md` exchange 4 —
they can be dropped in nearly verbatim. Check `40_contention/` (pgbench duel)
for the same disease before recording. Note `00_drift.sql` is fine — it
already targets s0 and documents that.

## Observation: students at s0 don't have labs/s1 at all

The chapter notes must tell students how to get the lab files while sitting on
the s0 tag — `git show s1:labs/s1/<file> > ...` or copies embedded in the
chapter notes. (The replication instructions say "copy from the s1 tag" but
give no command.)
