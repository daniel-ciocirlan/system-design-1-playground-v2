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
//   node labs/partner-sim/partner-sim.mjs             # one full pass, books 1 ticket
//   BOOK=0 node labs/partner-sim/partner-sim.mjs      # read-only pass
//   BASE_URL=http://host:8080 EMAIL=... PASSWORD=...  # knobs

const BASE_URL = process.env.BASE_URL || 'http://localhost:8080';
const API = `${BASE_URL}/v1`;
const EMAIL = process.env.EMAIL || 'customer42@example.com';
const PASSWORD = process.env.PASSWORD || 'demo';
const BOOK = process.env.BOOK !== '0';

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
const STANDING = { capacity: 'number', sold: 'number', remaining: 'number', priceMinorUnits: 'number' };
const LOGIN = { token: 'string', customer: { id: 'number', email: 'string', fullName: 'string' } };
const CONFIRMATION = { bookingId: 'number', eventId: 'number', status: 'string', seatIds: ['number'], totalMinorUnits: 'number', createdAt: 'string' };
const MY_BOOKING = { bookingId: 'number', eventName: 'string', venueName: 'string', startsAt: 'string', status: 'string', totalMinorUnits: 'number', seatCount: 'number', standingCount: 'number' };
const ERROR = { code: 'string', message: 'string', traceId: 'string' };

// ---------- api client ----------
async function call(method, path, { token, body, expect = [200] } = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(API + path, { method, headers, body: body ? JSON.stringify(body) : undefined });
  const json = await res.json().catch(() => fail(`${method} ${path}`, 'a JSON body', `HTTP ${res.status}, unparseable body`));
  if (!expect.includes(res.status)) {
    console.error(`\nUNEXPECTED STATUS on ${method} ${path}: ${res.status} (wanted ${expect})`);
    console.error(`  body: ${JSON.stringify(json)?.slice(0, 300)}`);
    process.exit(1);
  }
  if (res.status >= 400) assertShape(json, ERROR, `${method} ${path} error body`);
  return { status: res.status, json };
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

// 2. detail + availability on one event
const target = onSale[Math.floor(Math.random() * onSale.length)];
const { json: detail } = await call('GET', `/events/${target.id}`);
assertShape(detail, EVENT_DETAIL, 'detail');

const { json: availability } = await call('GET', `/events/${target.id}/availability`);
assertShape(availability, AVAILABILITY, 'availability');
for (const section of availability.sections) {
  if (section.kind === 'STANDING') assertShape(section.standing, STANDING, `availability.section[${section.id}].standing`);
}
console.log(`  event ${target.id} "${target.name}": ${availability.availableCapacity}/${availability.totalCapacity} available`);

if (BOOK) {
  // 3. log in and book one seat, asserting the money matches the published tier price
  const { json: login } = await call('POST', '/auth/login', { body: { email: EMAIL, password: PASSWORD } });
  assertShape(login, LOGIN, 'login');

  const tierPrice = Object.fromEntries(detail.pricingTiers.map((t) => [t.id, t.priceMinorUnits]));
  const seats = availability.sections
      .filter((s) => s.kind === 'SEATED')
      .flatMap((s) => s.rows.flatMap((r) => r.seats))
      .filter((s) => s.status === 'AVAILABLE');
  if (seats.length === 0) { console.log('  target sold out; skipping booking'); }
  else {
    let booked = false;
    for (let attempt = 0; attempt < 3 && !booked; attempt++) {
      const seat = seats[Math.floor(Math.random() * seats.length)];
      const { status, json } = await call('POST', `/events/${target.id}/bookings`,
          { token: login.token, body: { seatIds: [seat.id] }, expect: [201, 409] });
      if (status === 409) { console.log(`  409 ${json.code} (lost the race) — retrying another seat`); continue; }
      assertShape(json, CONFIRMATION, 'confirmation');
      if (json.totalMinorUnits !== tierPrice[seat.pricingTierId]) {
        fail('confirmation.totalMinorUnits', `the published tier price ${tierPrice[seat.pricingTierId]}`, json.totalMinorUnits);
      }
      console.log(`  booked seat ${seat.id} on booking #${json.bookingId} for ${json.totalMinorUnits} minor units`);
      booked = true;
    }

    // 4. the booking shows up under /me/bookings
    const { json: mine } = await call('GET', '/me/bookings', { token: login.token });
    assertShape(mine, [MY_BOOKING], 'myBookings');
    console.log(`  /me/bookings lists ${mine.length} booking(s)`);
  }
}

console.log(`\nPARTNER-SIM OK — ${checksRun} shape checks passed`);
