# Lab S6 — flying blind → instrumented

Two questions S5 left genuinely unanswerable without psql access and schema
knowledge:

1. **"Something's slow."** Before S6 the app recorded *no* request durations at
   all — the only stopwatch in the system was the client's (k6's summary, printed
   after the run ends). Grep the JSON logs for `duration`: zero hits.
2. **"We never got the webhook for booking N."** The answer lived in
   `select ... from outbox where payload like '%"bookingId":N%'` — a LIKE over a
   payload column, no link back to the request, no history of attempts, and no way
   to know whether the delivery worker was even alive (a dead loop logs nothing —
   absence of evidence is the only evidence).

## The fix, in three parts

- `/metrics` — hand-rolled RED + saturation + queue gauges (see the README's
  Observability section).
- V8: outbox rows carry the originating request's `correlation_id`; the worker
  re-enters it (MDC + `X-Correlation-Id` header) so one grep follows the whole story.
- `docker compose --profile obs up -d` — Prometheus (:9092) + Grafana (:3001) with
  the provisioned dashboard: RED row, saturation row, async row.

## The drills

```bash
./labs/s6/incident.sh
```

Degrades partner-sink (4s latency, 80% failures), runs 90s of booking traffic,
then heals it. On the dashboard: **booking p95 stays flat** (the S5 outbox armor,
finally visible as a picture) while `outbox_pending` and the oldest-age panel climb
and the deliveries panel flips from `delivered` to `retried`. After healing, the
backlog drains to zero. No booking ever noticed.

```bash
./labs/s6/find_webhook.sh <correlation-id>
```

The 3 AM question, answered in seconds: our log lines for that id (request +
every delivery attempt), the outbox row's status/attempts/age, and the partner's
own receipt log. Every `201 Created` response carries its `X-Correlation-Id`
header — that's the id the partner should quote when they call.

## Recorded numbers (this machine)

See `stations/s6.md` for the captured before/after evidence and the baseline
overhead measurement.
