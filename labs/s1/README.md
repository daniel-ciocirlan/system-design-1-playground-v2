# Lab S1 — the same data, three shapes

The same event's availability, materialized three ways, measured with three questions:

- **Q1** "is seat X free?"
- **Q2** "give me the whole seat map"
- **Q3** "how many seats left per section?"

All Postgres. Run everything through psql with timing on:

```bash
docker compose exec postgres psql -U ticketing -d ticketing
\timing on
```

## Files, in order

| File | What it does |
|---|---|
| `00_drift.sql` | The break that motivated S1 — run it against the **s0 tag** catalog (venue-as-string): same venue, disagreeing geometries. On the s1 schema it can't return rows anymore. |
| `10_document_model.sql` | Builds `availability_docs`: ONE JSONB document per event holding the whole seat map (shape B). |
| `20_counts_model.sql` | Builds `section_counts`: one row per section with an available count (shape C). |
| `30_questions.sql` | Q1/Q2/Q3 against all three shapes. Run each with `\timing on` and write the numbers down. |
| `40_contention/` | pgbench scripts: concurrent single-seat sales against normalized rows vs. against the document. This is where "aggregate boundary = lock boundary" stops being a slogan. |

## Contention demo (40)

```bash
docker cp labs/s1/40_contention/sell_normalized.sql system-design-1-playground-postgres-1:/tmp/
docker cp labs/s1/40_contention/sell_document.sql   system-design-1-playground-postgres-1:/tmp/

# 16 concurrent sellers, 10 seconds, random DIFFERENT seats (normalized rows):
docker compose exec postgres pgbench -n -U ticketing -d ticketing \
  -c 16 -j 4 -T 10 -f /tmp/sell_normalized.sql

# 16 concurrent sellers, all updating THE SAME event document:
docker compose exec postgres pgbench -n -U ticketing -d ticketing \
  -c 16 -j 4 -T 10 -f /tmp/sell_document.sql
```

Compare `tps`. Then look at the cost the document model pays per write:

```sql
select relname, n_dead_tup from pg_stat_user_tables
where relname in ('seats', 'availability_docs');
```

Every document "sale" rewrote a multi-KB tuple; every normalized sale rewrote ~100
bytes. Reset the docs table between runs with `10_document_model.sql` if needed.
