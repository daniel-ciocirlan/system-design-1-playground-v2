# partner-sim — the consumer that makes the contract real

A partner's integration against the v1 API, written the way partners actually write
them: it depends on specific fields, of specific types, at specific paths — and it
**fails loudly** the moment any of them changes. `docs/api.md` promises the shapes;
this script holds the server to them.

Zero dependencies, Node 18+.

```bash
docker compose up -d && ./gradlew seed        # if not already running
node labs/partner-sim/partner-sim.mjs         # full pass: catalog walk, detail,
                                              # availability, login, book, /me/bookings
BOOK=0 node labs/partner-sim/partner-sim.mjs  # read-only pass (no login/booking)
```

Exit 0 prints `PARTNER-SIM OK — N shape checks passed`. Any missing/renamed/retyped
field prints the exact JSON path that broke and exits 1.

## Breaking it on purpose (the S3 lab)

On a **throwaway branch**, rename one response field and watch a "harmless internal
cleanup" destroy a paying integration:

```bash
git switch -c s3-break-partner
# rename Event.venueName -> venue (record field in domain/Event.java + the mapper alias)
./gradlew compileJava && docker compose up -d --build app
node labs/partner-sim/partner-sim.mjs   # SHAPE VIOLATION at page[0].items[0].venueName
git switch master && git branch -D s3-break-partner
docker compose up -d --build app        # restore the real contract
```

Nothing in OUR build failed — the server compiles, its tests that don't pin the shape
pass, it serves traffic. Only the consumer knows. That asymmetry is the argument for
explicit versioning, documented catalogs, and contract tests.

## What it deliberately tolerates

Extra fields. The contract says additions within v1 are non-breaking, so the shape
checker verifies required fields and ignores unknown ones — exactly the leniency
docs/api.md asks of consumers.
