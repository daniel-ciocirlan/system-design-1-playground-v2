# Ticketing API — v1 reference

This document is the contract. If the API and this page disagree, one of them has a
bug — and a test (`ErrorCatalogContractTest`) fails the build when the error catalog
below drifts from what the code can actually emit.

## Versioning

The version is in the path: every consumer route lives under `/v1`. Within `v1`:

- **We may add** new endpoints, new optional request fields, and new response fields.
  Consumers must ignore response fields they don't recognize.
- **We will not** rename or remove a response field, change a field's type or meaning,
  change an endpoint's path or method, or repurpose an error code. Any of those is a
  breaking change and ships as `/v2` alongside a deprecation window for `/v1`.

Requests to old, unversioned paths (`/events`, `/auth/login`, …) return
`404 UNVERSIONED_PATH` with a pointer to the `/v1` equivalent — deliberately not a
redirect, so the migration is explicit and `POST` bodies are never replayed by a
client's redirect policy.

`GET /health` and `GET /ready` are unversioned on purpose: their consumer is the
infrastructure, not an API client.

## Authentication

Two consumer types, one header:

- **Customers** log in: `POST /v1/auth/login` with `{email, password}` returns
  `{token, customer}`. The session token dies with the server process.
- **Partners** hold a static token (`tk_live_…`) issued out of band. It never
  expires on its own and is revoked server-side; a revoked token gets
  `403 FORBIDDEN` (distinct from `401`: we know who you are, the answer is no).
  A partner acts through its service account — bookings it creates belong to it.

Either way: `Authorization: Bearer <token>` on endpoints marked **auth** below.
Tokens are opaque; do not parse them. See `docs/security.md` for the threat model.

## Conventions

- All bodies are JSON. Money is always **integer minor units** (`priceMinorUnits`,
  `totalMinorUnits`); there are no floats anywhere in the contract.
- Timestamps are ISO-8601 UTC strings (`2026-08-01T19:30:00Z`).
- Every response carries an `X-Correlation-Id` header (echoed from the request or
  generated). Quote it when reporting a problem — it keys our server-side logs.
- **Read-your-writes:** every write that changes availability (booking, hold
  create/confirm/release) answers with an `X-Consistency-Token` header. It is
  opaque — hold on to the newest one and send it back on subsequent reads, and
  those reads are guaranteed to include your write. Reads without a token may be
  served from a replica or a cache and can briefly trail reality (normally by
  milliseconds; sales and holds invalidate the cache immediately); that is fine
  for browsing and exactly wrong right after you paid. A malformed token is
  treated conservatively (the read is served fresh), never an error.

## Endpoints

| Method | Path | Auth | Returns |
|---|---|---|---|
| POST | `/v1/auth/login` | — | `{token, customer}` |
| GET | `/v1/auth/me` | auth | current customer |
| GET | `/v1/events?limit=&cursor=` | — | paginated event list (see below) |
| GET | `/v1/events/{id}` | — | event detail: sections + pricing tiers |
| GET | `/v1/events/{id}/availability` | — | full seat map + standing capacity per section |
| POST | `/v1/events/{id}/bookings` | auth | `201` booking confirmation |
| POST | `/v1/events/{id}/holds` | auth | `201` hold: exclusive claim on inventory, expires after the TTL |
| POST | `/v1/holds/{id}/confirm` | auth | `201` booking confirmation — charges and consumes the hold |
| DELETE | `/v1/holds/{id}` | auth | `204` release the hold early (idempotent) |
| GET | `/v1/me/bookings` | auth | the caller's bookings |
| GET | `/v1/organizers/{id}/events` | — | events per organizer (unpaginated — small) |

### Pagination: `GET /v1/events`

Cursor-based. The response is:

```json
{ "items": [ ... ], "nextCursor": "MjAyNi0wOC0wMVQxOTozMDowMFp8NDI" }
```

- `limit` — page size, 1–100, default 20.
- `cursor` — the `nextCursor` value from the previous page, passed back **unmodified**.
  Omit it for the first page.
- `nextCursor` is always present: a string when another page exists, `null` on the
  last page. Branch on `null`; never infer the end from a short page.

```mermaid
sequenceDiagram
    participant P as Consumer
    participant API as GET /v1/events
    P->>API: ?limit=20
    API-->>P: 20 items, nextCursor "Mj...Qz"
    P->>API: ?limit=20&cursor=Mj...Qz
    API-->>P: 20 items, nextCursor "Nk...x1"
    P->>API: ?limit=20&cursor=Nk...x1
    API-->>P: 10 items, nextCursor null
    Note over P,API: null = the end. A FULL page can also be the last one — only the cursor knows.
```
- The cursor is **opaque**. Do not parse, construct, or store it long-term; its
  format may change at any time without a version bump. A malformed cursor is a
  `400 VALIDATION_FAILED`.
- A cursor walk is **stable under concurrent writes**: every event that exists for
  the whole walk is returned exactly once. (This is why `offset` is not offered:
  offset pages shift when rows are inserted or deleted ahead of your position,
  silently duplicating or skipping items.)
- `offset` is rejected with `400 VALIDATION_FAILED` and a message pointing here.

### Booking: `POST /v1/events/{id}/bookings`

Body: `{"seatIds": [1,2], "standing": [{"sectionId": 7, "quantity": 2}]}` — any mix,
at least one of the two. `201` returns the confirmation with `bookingId`, `status`
and `totalMinorUnits`. Losing a race for a seat is a `409`, a declined card is a
`402` — both are expected outcomes, not errors; see the catalog.

### Idempotency (strongly recommended for machine callers)

Send an `Idempotency-Key` header (8–128 chars; a UUID per **intent**, not per
request). The guarantee: **one key, at most one executed booking** —

- Retrying the same key + same body returns the original response **byte-identical**,
  marked with `Idempotency-Replayed: true`. Nothing is booked or charged again.
- Concurrent duplicates wait for the original and receive its result; if the
  original is still unresolved after a bound, they get `409
  IDEMPOTENCY_KEY_IN_FLIGHT` — retry to collect the outcome.
- Same key with a **different** body is a client bug: `422 IDEMPOTENCY_KEY_REUSE`.
- Terminal failures that moved no money (a `409` conflict, a `402` decline) release
  the key: retrying it is a fresh attempt.

Without a key, a retry after a timeout can execute the intent twice — with a card
charge each time. Machine callers that retry MUST send keys.

```mermaid
sequenceDiagram
    participant P as Partner (timeout + retry)
    participant A as API
    P->>A: POST bookings, Idempotency-Key: K
    Note over P: times out — outcome unknown
    P->>A: POST bookings, Idempotency-Key: K (retry)
    Note over A: K is claimed — wait for the original, don't re-execute
    A-->>P: 201, the ORIGINAL response, Idempotency-Replayed: true
```

### Holds: reserve now, pay inside the window

`POST /v1/events/{id}/holds` takes the same body as a booking and claims the
inventory **without charging**: held seats show `status: "HELD"` in availability,
held standing capacity appears in `standing.held`, and neither is bookable by
anyone else. The response carries `holdId` and `expiresAt` (TTL is server-side,
currently 5 minutes). Then:

- `POST /v1/holds/{id}/confirm` (no body) charges the held total and converts the
  hold into a booking atomically. Confirm is idempotent through the hold itself —
  confirming a confirmed hold returns the same booking. A declined card keeps the
  hold alive; fix the payment method and confirm again inside the window.
- `DELETE /v1/holds/{id}` releases early; expiry releases automatically. Expired
  or released holds refuse to confirm with `409 HOLD_NOT_ACTIVE`.

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : POST holds — inventory claimed, clock starts
    ACTIVE --> CONFIRMED : confirm — charged, inventory becomes a booking
    ACTIVE --> RELEASED : DELETE — inventory returns
    ACTIVE --> EXPIRED : TTL passes — inventory returns
    ACTIVE --> ACTIVE : confirm declined (402) — hold survives, try again
```

### Webhooks (partners)

Partners with a registered webhook receive `booking.created` events by POST. Each
delivery carries `X-Webhook-Event`, `X-Webhook-Delivery` (unique id) and
`X-Webhook-Signature: sha256=<hex>` — the HMAC-SHA256 of the raw body with your
shared secret; verify it before trusting the payload. Delivery is **at-least-once**
with exponential backoff: dedupe on `X-Webhook-Delivery`. Respond 2xx to
acknowledge; anything else is retried.

Deliveries also carry `X-Correlation-Id`: the trace id of the request that created
the event (the same id that request's response carried). Log it — when you ask us
"where is our webhook?", that id is the fastest possible answer, on both sides.

## Errors

Every non-2xx response has the same envelope:

```json
{ "code": "SEAT_ALREADY_SOLD", "message": "human-readable detail", "traceId": "…", "fields": [ ... ] }
```

`code` is the machine-readable contract — branch on it, never on `message`, which
may be reworded at any time. `fields` appears only on validation failures, one
`{field, message}` entry per problem. `traceId` links the response to our logs.

### Error catalog

Every `code` the v1 API can return. A code's meaning is frozen for the lifetime of
`v1`; new codes may be added (consumers should treat an unknown code on a known
status like the closest generic one).

| Code | HTTP | When |
|---|---|---|
| `VALIDATION_FAILED` | 400 | malformed input: bad body, bad path/query param, malformed cursor, `offset` supplied |
| `UNAUTHORIZED` | 401 | missing/invalid/expired bearer token on an auth endpoint |
| `PAYMENT_DECLINED` | 402 | the gateway declined the charge; nothing was booked |
| `FORBIDDEN` | 403 | the credential is recognized and the access is refused (e.g. a disabled partner) |
| `NOT_FOUND` | 404 | no such resource, or no such route |
| `UNVERSIONED_PATH` | 404 | you called a pre-versioning path; the message points at the `/v1` equivalent |
| `EVENT_NOT_ON_SALE` | 409 | the event exists but is not currently selling |
| `SEAT_ALREADY_SOLD` | 409 | another booking took one of the requested seats first; nothing was charged |
| `SEAT_ALREADY_HELD` | 409 | someone's active hold owns one of the requested seats; it frees if their hold expires |
| `STANDING_SOLD_OUT` | 409 | a standing section lacks the requested quantity (sold + held); nothing was charged |
| `HOLD_NOT_ACTIVE` | 409 | the hold expired, was released, or was already confirmed — take a new hold |
| `CONFIRM_IN_FLIGHT` | 409 | this hold's payment is executing right now; retry shortly for its outcome |
| `BOOKING_CONFLICT` | 409 | another booking raced yours; nothing was charged — safe to retry |
| `IDEMPOTENCY_KEY_IN_FLIGHT` | 409 | the original request with this key is still executing; retry to collect its result |
| `IDEMPOTENCY_KEY_REUSE` | 422 | this key was already used for a different request; keys are per-intent |
| `TENANT_OVER_CAPACITY` | 429 | this event's organizer is over their request-rate budget; honor `Retry-After` — other organizers' events are unaffected |
| `INTERNAL_ERROR` | 500 | unexpected server fault; report the `traceId` |
| `PAYMENT_UNAVAILABLE` | 502 | payment gateway unreachable; the booking was not confirmed |
| `SHUTTING_DOWN` | 503 | the instance is draining for shutdown; retry against the pool |
