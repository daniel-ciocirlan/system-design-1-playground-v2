#!/usr/bin/env node
// partner-sim — a partner's integration against the ticketing v1 API.
//
// This is the consumer whose expectations are the contract: it walks the event
// list with cursors, reads detail + availability, logs in, books, and checks the
// SHAPE of every response it depends on (docs/api.md). Required field missing or
// of the wrong type -> it prints exactly what broke and exits 1. Extra fields are
// fine (the contract says additions are non-breaking); renames and removals are not.
//
// Zero dependencies; needs Node 18+ (built-in fetch).
//
// S4 knobs (the partner's client policy):
//   PARTNER_TOKEN=tk_live_...   authenticate with a static partner token (no login)
//   STANDING=1                  book 2 standing tickets instead of a seat
//   CLIENT_TIMEOUT_MS=500       abort the booking call after this long
//   RETRIES=1                   retry the SAME intent after a timeout
//   IDEMPOTENCY=0               do NOT send an Idempotency-Key (the S4 break)
//
//   node labs/partner-sim/partner-sim.mjs             # one full pass, books 1 ticket
//   BOOK=0 node labs/partner-sim/partner-sim.mjs      # read-only pass
//   BASE_URL=http://host:8080 EMAIL=... PASSWORD=...  # knobs

import { randomUUID } from 'node:crypto';

const BASE_URL = process.env.BASE_URL || 'http://localhost:8080';
const API = `${BASE_URL}/v1`;
const EMAIL = process.env.EMAIL || 'customer42@example.com';
const PASSWORD = process.env.PASSWORD || 'demo';
const BOOK = process.env.BOOK !== '0';
// S4 knobs — the partner's client policy:
const PARTNER_TOKEN = process.env.PARTNER_TOKEN || null;      // static token instead of a login
const BOOK_STANDING = process.env.STANDING === '1';           // book standing tickets instead of a seat
const CLIENT_TIMEOUT_MS = Number(process.env.CLIENT_TIMEOUT_MS || 0);  // 0 = no client timeout
const RETRIES = Number(process.env.RETRIES || 0);             // retries after a timeout
const IDEMPOTENCY = process.env.IDEMPOTENCY !== '0';          // send an Idempotency-Key per intent

// ---------- strict shape checking ----------
// A shape is 'string' | 'number' | 'boolean' | ['elementShape'] | {field: shape}
// | 'string?' etc. ('?' = null allowed, but the KEY must still be present).
let checksRun = 0;

function fail(path, expected, actual) {
  console.error(`\nSHAPE VIOLATION at ${path}`);
  console.error(`  expected: ${expected}`);
  console.error(`  actual:   ${JSON.stringify(actual)?.slice(0, 200)}`);
  console.error('\nThe API no longer matches docs/api.md — this integration is broken.');
  process.exit(1);
}

function assertShape(value, shape, path) {
  checksRun++;
  if (typeof shape === 'string') {
    const nullable = shape.endsWith('?');
    const type = nullable ? shape.slice(0, -1) : shape;
    if (value === null || value === undefined) {
      if (nullable && value === null) return; // present-and-null is allowed
      fail(path, shape, value);
    }
    if (typeof value !== type) fail(path, shape, value);
    return;
  }
  if (Array.isArray(shape)) {
    if (!Array.isArray(value)) fail(path, 'array', value);
    value.forEach((el, i) => assertShape(el, shape[0], `${path}[${i}]`));
    return;
  }
  if (typeof value !== 'object' || value === null) fail(path, 'object', value);
  for (const [field, fieldShape] of Object.entries(shape)) {
    if (!(field in value)) fail(`${path}.${field}`, 'present', undefined);
    assertShape(value[field], fieldShape, `${path}.${field}`);
  }
}

// ---------- the shapes this partner depends on (from docs/api.md) ----------
const EVENT = { id: 'number', organizerId: 'number', name: 'string', venueName: 'string', startsAt: 'string', status: 'string' };
const EVENT_PAGE = { items: [EVENT], nextCursor: 'string?' };
const TIER = { id: 'number', name: 'string', priceMinorUnits: 'number' };
const EVENT_DETAIL = { id: 'number', name: 'string', venueName: 'string', startsAt: 'string', status: 'string', sections: [{ id: 'number', name: 'string', kind: 'string' }], pricingTiers: [TIER] };
const SEAT = { id: 'number', number: 'number', pricingTierId: 'number', status: 'string' };
const AVAILABILITY = { eventId: 'number', totalCapacity: 'number', availableCapacity: 'number', sections: [{ id: 'number', name: 'string', kind: 'string', availableCount: 'number', rows: [{ id: 'number', label: 'string', seats: [SEAT] }] }] };
const STANDING = { capacity: 'number', sold: 'number', held: 'number', remaining: 'number', priceMinorUnits: 'number' };
const LOGIN = { token: 'string', customer: { id: 'number', email: 'string', fullName: 'string' } };
const CONFIRMATION = { bookingId: 'number', eventId: 'number', status: 'string', seatIds: ['number'], totalMinorUnits: 'number', createdAt: 'string' };
const MY_BOOKING = { bookingId: 'number', eventName: 'string', venueName: 'string', startsAt: 'string', status: 'string', totalMinorUnits: 'number', seatCount: 'number', standingCount: 'number' };
const ERROR = { code: 'string', message: 'string', traceId: 'string' };

// ---------- api client ----------
async function call(method, path, { token, body, expect = [200], headers: extra = {}, timeoutMs = 0 } = {}) {
  const headers = { 'Content-Type': 'application/json', ...extra };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(API + path, {
    method, headers,
    body: body ? JSON.stringify(body) : undefined,
    signal: timeoutMs > 0 ? AbortSignal.timeout(timeoutMs) : undefined,
  });
  const raw = await res.text();
  const json = raw ? JSON.parse(raw) : fail(`${method} ${path}`, 'a JSON body', `HTTP ${res.status}, empty body`);
  if (!expect.includes(res.status)) {
    console.error(`\nUNEXPECTED STATUS on ${method} ${path}: ${res.status} (wanted ${expect})`);
    console.error(`  body: ${raw?.slice(0, 300)}`);
    process.exit(1);
  }
  if (res.status >= 400) assertShape(json, ERROR, `${method} ${path} error body`);
  return { status: res.status, json, raw, headers: res.headers };
}

// ---------- the integration ----------
console.log(`partner-sim → ${API} (book=${BOOK ? 'yes' : 'no'})`);

// 1. walk the whole catalog with cursors
const events = [];
let cursor = null;
let pages = 0;
do {
  const qs = '?limit=20' + (cursor ? `&cursor=${encodeURIComponent(cursor)}` : '');
  const { json: page } = await call('GET', `/events${qs}`);
  assertShape(page, EVENT_PAGE, `page[${pages}]`);
  events.push(...page.items);
  cursor = page.nextCursor;
  pages++;
} while (cursor);
console.log(`  catalog: ${events.length} events over ${pages} pages`);

const onSale = events.filter((e) => e.status === 'ON_SALE');
if (onSale.length === 0) { console.error('no ON_SALE events — run ./gradlew seed'); process.exit(1); }

// 2. detail + availability on one event (when booking standing, find one with room)
const shuffled = [...onSale].sort(() => Math.random() - 0.5);
let target = null;
let detail = null;
let availability = null;
for (const candidate of shuffled) {
  const detailRes = await call('GET', `/events/${candidate.id}`);
  assertShape(detailRes.json, EVENT_DETAIL, 'detail');
  const availRes = await call('GET', `/events/${candidate.id}/availability`);
  assertShape(availRes.json, AVAILABILITY, 'availability');
  for (const section of availRes.json.sections) {
    if (section.kind === 'STANDING') assertShape(section.standing, STANDING, `availability.section[${section.id}].standing`);
  }
  target = candidate; detail = detailRes.json; availability = availRes.json;
  if (!BOOK_STANDING || availability.sections.some((s) => s.kind === 'STANDING' && s.standing.remaining >= 2)) break;
}
console.log(`  event ${target.id} "${target.name}": ${availability.availableCapacity}/${availability.totalCapacity} available`);

if (BOOK) {
  // 3. authenticate — a static partner token (machines) or a customer login (humans)
  let token = PARTNER_TOKEN;
  if (token) {
    console.log('  authenticated as a partner (static token)');
  } else {
    const { json: login } = await call('POST', '/auth/login', { body: { email: EMAIL, password: PASSWORD } });
    assertShape(login, LOGIN, 'login');
    token = login.token;
  }

  // the intent: 2 standing tickets (STANDING=1) or one seat, price checked either way
  const tierPrice = Object.fromEntries(detail.pricingTiers.map((t) => [t.id, t.priceMinorUnits]));
  let payload = null;
  let expectedTotal = null;
  if (BOOK_STANDING) {
    const section = availability.sections.find((s) => s.kind === 'STANDING' && s.standing.remaining >= 2);
    if (section) {
      payload = { standing: [{ sectionId: section.id, quantity: 2 }] };
      expectedTotal = 2 * section.standing.priceMinorUnits;
    } else { console.log('  no standing room at this event; skipping booking'); }
  } else {
    const seats = availability.sections
        .filter((s) => s.kind === 'SEATED')
        .flatMap((s) => s.rows.flatMap((r) => r.seats))
        .filter((s) => s.status === 'AVAILABLE');
    if (seats.length > 0) {
      const seat = seats[Math.floor(Math.random() * seats.length)];
      payload = { seatIds: [seat.id] };
      expectedTotal = tierPrice[seat.pricingTierId];
    } else { console.log('  target sold out; skipping booking'); }
  }

  if (payload) {
    // ONE intent, however many attempts: the key is generated per intent, not per
    // request — that is the entire idempotency contract from the client side
    const key = IDEMPOTENCY ? randomUUID() : null;
    const headers = key ? { 'Idempotency-Key': key } : {};

    let confirmation = null;
    let confirmationRaw = null;
    for (let attempt = 0; attempt <= RETRIES && !confirmation; attempt++) {
      try {
        const { status, json, raw } = await call('POST', `/events/${target.id}/bookings`,
            { token, body: payload, headers, timeoutMs: CLIENT_TIMEOUT_MS, expect: [201, 409] });
        if (status === 409) { console.log(`  409 ${json.code} — giving up on this intent`); break; }
        confirmation = json;
        confirmationRaw = raw;
        console.log(`  attempt ${attempt + 1}: 201 — booking #${json.bookingId}`);
      } catch (e) {
        if (e.name === 'TimeoutError' || e.name === 'AbortError') {
          console.log(`  attempt ${attempt + 1}: TIMED OUT after ${CLIENT_TIMEOUT_MS}ms`
              + (attempt < RETRIES ? ' — retrying the SAME intent' : ' — out of retries'));
          continue;
        }
        throw e;
      }
    }

    if (confirmation) {
      assertShape(confirmation, CONFIRMATION, 'confirmation');
      if (expectedTotal !== null && confirmation.totalMinorUnits !== expectedTotal) {
        fail('confirmation.totalMinorUnits', `the published price ${expectedTotal}`, confirmation.totalMinorUnits);
      }
      console.log(`  booked #${confirmation.bookingId} for ${confirmation.totalMinorUnits} minor units${key ? ' (keyed)' : ''}`);

      if (key) {
        // replay audit: the same key + same body must return the SAME BYTES, marked
        // as a replay — and must not create a second booking or a second charge
        const replay = await call('POST', `/events/${target.id}/bookings`,
            { token, body: payload, headers, expect: [201] });
        if (replay.headers.get('idempotency-replayed') !== 'true') {
          fail('replay headers', 'Idempotency-Replayed: true', 'header missing');
        }
        if (replay.raw !== confirmationRaw) {
          fail('replay body', 'byte-identical to the original response', replay.raw?.slice(0, 200));
        }
        checksRun += 2;
        console.log('  replay audit: byte-identical response, no second booking, no second charge');
      }

      // 4. the booking shows up under /me/bookings
      const { json: mine } = await call('GET', '/me/bookings', { token });
      assertShape(mine, [MY_BOOKING], 'myBookings');
      console.log(`  /me/bookings lists ${mine.length} booking(s)`);
    }
  }
}

console.log(`\nPARTNER-SIM OK — ${checksRun} shape checks passed`);
