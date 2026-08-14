# Errata

Every defect found in this repo after a station was published, and what was done
about it. Newest first.

## How the repo handles fixes

The course keeps **one tag per station** (`s0` … `s12`). Two kinds of thing live
in those tags, and they have opposite lifecycles:

- **The application** — `src/`, migrations, `docs/api.md`. Its history *is* the
  pedagogy: the S2 version must differ from the S4 version. This is immutable.
- **The instruments** — `labs/`, `labs/gauntlet/`, `k6/`, the sims, `bin/`.
  These are tools, and there is no pedagogical value in running a *buggy* lab.

But "instruments are always newest" is too coarse, and the migration proved it.
Instruments split again:

- **Station-agnostic tooling** — `bin/`, the gauntlet *runner* and `common.sh`,
  this file. Genuinely always-newest; identical at every tag.
- **Station-scoped instruments** — `labs/sN/`, the gauntlet's *weapons*, the k6
  profiles, the sims. These are **coupled to the API and schema of the station
  that owns them**, and forcing the newest version backwards breaks them:
  `labs/s2/burst.sh` posts to `/auth/login`, because `/v1` does not exist until
  S3; `labs/s6/find_webhook.sh` reads one `app` container, because blue/green
  arrives at S7; `labs/s8/drop_event.sh` gained cache invalidation at S10, which
  has nothing to invalidate at S8. The gauntlet itself is introduced at **s3**,
  and even the weapons replaying *S2's* attacks speak `/v1` — capping the
  arsenal by weapon number alone shipped an arsenal to `s2` that 404s.

So the rule for a fix is: **apply it at the station where the file is used, and
propagate it forward only as far as it stays true.** A portability fix
(`date +%s%N`) travels the whole way. A fix that assumes a later station's
schema does not travel backwards at all.

Because both live in the same tags, fixing an instrument means rewriting the
tag. So: **tags in this repo are mutable by errata.** When a fix lands you will
see it here, and you pick it up with:

```bash
git fetch --tags --force
```

If you have your own work on a branch off a station tag, rebase it onto the
updated tag; the instrument fixes never touch `src/`, so conflicts are unlikely.

Maintainer side, the same operation is one command — see `bin/propagate-fix`,
which rewrites the station's commit, replays every later commit, and re-points
every affected tag.

## Conventions

- **`bin/doctor`** — run it when anything behaves strangely. It checks the whole
  class of faults that cost time and teach nothing: Docker API drift breaking
  Testcontainers, a Node shim shadowing your version manager, a squatted port, a
  stale Gradle daemon.
- **`bin/verify-station N`** — brings up a fresh stack, seeds, runs the tests,
  the station's opt-in lab scripts and the gauntlet capped at station N. Every
  station is verified with this before it is recorded.
- **The story of each station's commits** lives in the chapter's companion
  appendix (file order + full code), *not* in git: each station is one tag, not
  a commit sequence. That is deliberate — the walkthrough is the better teacher,
  and it stays correct when the tags are re-cut.

---

## 2026-08-14 — repo layout migration (all tags re-cut)

Every tag from `s0` forward has a new hash. **The application source is
byte-identical at all thirteen tags** — verified against the `archive/s*` tags,
which are kept as the pre-migration record. Only instruments moved.

| # | Change | Why |
|---|---|---|
| 1 | **`labs/sN/` now ships at tag `s(N-1)`** | The labs are needed *while walking station N*, which is done sitting at `s(N-1)`. Every station's notes previously had to say `git show sN:labs/sN/x > labs/sN/x` — friction, and it leaks the answer. |
| 2 | **k6 profiles follow the same rule** | `race.js` now at `s1`, `deploy.js` at `s6`, `onsale.js` at `s7`. Each station keeps its own `baseline.js`, which legitimately evolves. |
| 3 | **The gauntlet is one file per weapon** plus a runner | A weapon can be fixed without touching the runner; a crashing weapon can no longer take down the run (it did, at S4); the arsenal's growth is visible as files appearing. `STATION=N` caps it, `WEAPON=<substr>` selects one, and every weapon runs standalone. |
| 4 | Portability pass over all 19 weapons | Students are on macOS, where bash is still 3.2 and `date` is BSD: `date +%s%N` (×3, silently yielding a literal `N`), `shuf`, `mapfile`, `head -n -1`, empty arrays under `set -u`. |

Pick it up with `git fetch --tags --force`. If you have work on a branch off a
station tag, rebase it onto the new tag — nothing under `src/` changed.

## 2026-08-07 — S4 (found during the S4 walkthrough)

| # | Symptom | Fix |
|---|---|---|
| 1 | The station's central property — concurrent duplicates converge on one execution — had **no runnable demo**. `IdempotencyIT`'s 16-thread barrier is invisible inside JUnit, and the gauntlet's "retry storm" weapon is *sequential*: it proves replay, not convergence. | Added **`labs/s4/retry_storm.sh`** — N simultaneous requests under one key, printing per-request status/elapsed/replayed plus the database's verdict. The elapsed column is the payload: losers finish ~35ms behind the winner, which is the 40ms poll tick, making the wait visible without reading code. |
| 2 | §7 (the unheard charge) was **prose in a README**, not a script, and left the student to remember to reset a 3-second gateway knob. | Added **`labs/s4/unheard_charge.sh`** — one command; books, retries the same key, prints LEDGER 1 (ours) and LEDGER 2 (the gateway's) side by side, restores the knob via an EXIT trap. |
| 3 | `labs/s4/double_charge.sql` query 2 scoped its recency filter to **1 hour**. Recorded at a realistic pace the break and the fix demo are 20–40 minutes apart, so the *break's* double-charge pair is still returned when the fix is demonstrated — the station's climax reads as a failure. | Window narrowed to **5 minutes**, with the constraint documented in the file: it must be shorter than the gap between the two demos. |
| 4 | `date +%s%N` is **GNU-only**; on macOS it emits a literal `N`. In `retry_storm.sh` this killed the entire elapsed column; in the gauntlet's `GKEY` it fails **silently** — the weapon still passes while carrying broken code. | Timing now comes from `curl -w '%{time_total}'`; keys use `$(date +%s)-$$`. All labs audited for GNU-isms. |
| 5 | `grep -lic` (mutually exclusive flags) reported "15 of 8" replays. | `grep -il … \| wc -l`. |
| 6 | The gauntlet **crashed instead of reporting** on a seeded-out database: `BODY4`/`EV4` are defined inside the retry-storm weapon's `else` branch but used unconditionally by the next two weapons, and the file runs under `set -u`. A regression arsenal that crashes tells you nothing. | Gauntlet split into one file per weapon, each with its own target lookup and guard, each run as an isolated subprocess by the runner. |
| 7 | The S4 weapons hardcode the seeded partner tokens (`tk_live_tickethub_…`, `tk_live_retired_partner_…`) with no note of the coupling. | Documented in the station notes and in `labs/gauntlet/README.md`. |

## 2026-07-29 — S3 (found during the S3 walkthrough)

| # | Symptom | Fix |
|---|---|---|
| 1 | `labs/s3/walk.sh` dies **silently** when a page request fails — commit C's whole demo is the 400 pointer it was swallowing. | Print the error body. |
| 2 | `partner-sim` requires **Node ≥ 18** (global fetch) and died with a bare `SyntaxError` on older Node. | Documented, plus a first-line guard; `bin/doctor` now checks it, including the pnpm-shim-shadowing-nvm case that caused it. |
| 3 | Students sitting on an earlier tag had no way to obtain a station's lab files. | Each station's `labs/sN/` now ships in the **previous** tag, where it is actually used. |

## 2026-07-24 — S1 (found during the S1 walkthrough)

| # | Symptom | Fix |
|---|---|---|
| 1 | The three-shapes lab files (`labs/s1/10_document_model.sql`, `20_counts_model.sql`, `30_questions.sql`) were written against the **post-change** S1 schema, but the lesson runs them on the S0 state — students hit `relation venue_sections does not exist`. | Rewritten against the S0 schema (`sections → seat_rows → seats`), which is where they run. |

## Standing environment notes (not defects — the world moving)

- **Testcontainers vs. the Docker API.** If `./gradlew test` dies inside
  Testcontainers, pin the API version your daemon reports:
  `export DOCKER_API_VERSION=$(docker version --format '{{.Server.APIVersion}}')`.
  `bin/doctor` prints the exact line for your machine.
- **Ports.** The stack binds 8080 (app), 5432 (postgres) and 9090 (payment-sim).
  If you run Prometheus or Grafana on their defaults you will collide with 9090
  — remap yours, or the observability station's. `bin/doctor` detects squatters.
