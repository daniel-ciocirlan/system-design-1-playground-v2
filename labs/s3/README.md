# S3 lab — offset drift vs cursor stability

Offset pagination addresses a page by **row position** ("rows 30–39 of the current
sort"). Positions move whenever rows are inserted or deleted ahead of the reader, so
a walker sees rows twice (insert shifted everything right) or never (delete shifted
everything left). A keyset cursor addresses a page by **value** ("rows after
`(starts_at, id) = X`") — values don't move, so concurrent writes can't shift the
reader's position.

```mermaid
sequenceDiagram
    participant R as Reader (offset walk)
    participant DB as Catalog
    participant W as Writer (churn)
    R->>DB: page 1 = rows at positions 0–9
    W->>DB: INSERT a row that sorts before position 10
    Note over DB: every later row shifts RIGHT by one
    R->>DB: page 2 = rows at positions 10–19
    Note over R: old row 9 is now at position 10 — returned AGAIN (duplicate)
    W->>DB: DELETE a row before position 20
    Note over DB: every later row shifts LEFT by one
    R->>DB: page 3 = rows at positions 20–29
    Note over R: the row that slid from 20 to 19 was NEVER returned (skip)
```

The cursor walk is immune: its "position" is the value `(starts_at, id)` of the last
row it saw, and values don't move when neighbors come and go.

## Run it

The head-to-head needs a build where both modes are live: **s3 mid-station commit B**
(cursor added alongside offset, before offset is rejected). On the final s3 build,
offset mode just gets the helpful 400 — also worth showing.

```bash
docker compose up -d --build && ./gradlew seed

./labs/s3/churn.sh &              # terminal 1: rewrite the catalog ~5x/sec
./labs/s3/walk.sh offset          # terminal 2: SKIPPED/DUPLICATE lines appear
./labs/s3/walk.sh cursor          # same churn: exact-once
kill %1                           # stop the churn

# clean up the drift rows
docker compose exec -T postgres psql -U ticketing -d ticketing \
  -c "delete from events where name like 'DRIFT-%'"
```

The audit set is the seeded (non-DRIFT) events — present for the entire walk, so any
correct pagination must return each exactly once. The walker deliberately dawdles
(`PAUSE_MS=150` between pages): drift needs writes to land *while a reader is
mid-walk*, which is precisely what a real client paging a live catalog looks like.

## Knobs

- `TICK_MS` (churn, default 200) — churn speed.
- `PAGE` / `PAUSE_MS` (walk, defaults 10 / 150) — smaller+slower pages = more drift.
- `EVENTS_URL` — point the walker elsewhere, e.g. the unversioned s2 API:
  `EVENTS_URL=http://localhost:8080/events ./labs/s3/walk.sh offset`
