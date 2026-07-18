// Noisy-neighbor profile (S11) — two tenants, one substrate.
// Tenant B runs a steady, well-behaved storefront load (browse + a few
// bookings) against ITS events. Tenant A (MEGACORP) gets an on-sale spike
// against ONE hot event. The number that matters is B's latency — measured
// separately per scenario — because B did nothing differently in either leg.
//
//   # leg 1 — B alone (the healthy baseline)
//   SPIKE_RPS=0 A_EVENT=<id> K6_SCRIPT=neighbor.js docker compose --profile load run --rm k6
//   # leg 2 — B during A's spike
//   SPIKE_RPS=800 A_EVENT=<id> K6_SCRIPT=neighbor.js docker compose --profile load run --rm k6
//
// Read the summary as: b_availability / b_booking p95+p99 across the two legs.
// A's own numbers (a_*) are reported but are not the point — A chose the spike.

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const API = `${BASE_URL}/v1`;
const DURATION = __ENV.DURATION || '60s';
const SPIKE_RPS = Number(__ENV.SPIKE_RPS || 0);   // 0 = leg 1, B alone
const A_EVENT = Number(__ENV.A_EVENT || 0);       // MEGACORP's hot event id
const B_BROWSE_RPS = Number(__ENV.B_BROWSE_RPS || 20);
const B_BOOK_RPS = Number(__ENV.B_BOOK_RPS || 5);
const MAX_VUS = Number(__ENV.MAX_VUS || 400);
const LOGIN_POOL = Number(__ENV.LOGIN_POOL || 40);

const aBooked = new Counter('a_spike_booked');
const aConflict = new Counter('a_spike_conflict');
const aShed = new Counter('a_spike_shed');
const bConflict = new Counter('b_booking_conflict');

const scenarios = {
  b_browse: {
    executor: 'constant-arrival-rate', exec: 'bBrowse',
    rate: B_BROWSE_RPS, timeUnit: '1s', duration: DURATION,
    preAllocatedVUs: 30, maxVUs: 100,
  },
  b_book: {
    executor: 'constant-arrival-rate', exec: 'bBook',
    rate: B_BOOK_RPS, timeUnit: '1s', duration: DURATION,
    preAllocatedVUs: 15, maxVUs: 50,
  },
};
if (SPIKE_RPS > 0) {
  scenarios.a_spike = {
    executor: 'ramping-arrival-rate', exec: 'aSpike',
    startRate: 0, timeUnit: '1s',
    stages: [
      { target: SPIKE_RPS, duration: '10s' },  // the doors open
      { target: SPIKE_RPS, duration: DURATION },
    ],
    preAllocatedVUs: 100, maxVUs: MAX_VUS,
  };
}

export const options = {
  scenarios,
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  // deliberately un-gating bounds: their only job is to force k6 to break the
  // summary out per tag — this profile MEASURES interference, it doesn't fail on it
  thresholds: {
    'http_req_duration{name:b_availability}': ['p(99)<60000'],
    'http_req_duration{name:b_booking}': ['p(99)<60000'],
    'http_req_duration{name:a_availability}': ['p(99)<60000'],
    'http_req_duration{name:a_booking}': ['p(99)<60000'],
  },
};

export function setup() {
  if (SPIKE_RPS > 0 && A_EVENT === 0) {
    fail('SPIKE_RPS is set but A_EVENT is not — run labs/s11/make_tenant.sh and pass its event id');
  }
  const tokens = [];
  for (let i = 1; i <= LOGIN_POOL; i++) {
    const res = http.post(`${API}/auth/login`,
        JSON.stringify({ email: `customer${i}@example.com`, password: 'demo' }),
        { headers: { 'Content-Type': 'application/json' }, tags: { name: 'login' } });
    if (res.status !== 200) {
      fail(`login failed for customer${i} (${res.status}) — run ./gradlew seed first`);
    }
    tokens.push(res.json('token'));
  }
  // B's world: every ON_SALE event that is NOT the neighbor's hot one
  const res = http.get(`${API}/events?limit=100`, { tags: { name: 'list_events' } });
  const bEvents = res.json('items')
      .filter((e) => e.status === 'ON_SALE' && e.id !== A_EVENT)
      .map((e) => e.id);
  if (bEvents.length === 0) {
    fail('no ON_SALE events for tenant B — seed the catalog');
  }
  console.log(`setup: tenant B on ${bEvents.length} events; tenant A ${
      SPIKE_RPS > 0 ? `spiking event ${A_EVENT} at ${SPIKE_RPS} rps` : 'idle'}`);
  return { tokens, bEvents };
}

const pick = (arr) => arr[Math.floor(Math.random() * arr.length)];

export function bBrowse(data) {
  const id = pick(data.bEvents);
  const res = http.get(`${API}/events/${id}/availability`, { tags: { name: 'b_availability' } });
  check(res, { 'b availability 200': (r) => r.status === 200 });
}

export function bBook(data) {
  const id = pick(data.bEvents);
  const availability = http.get(`${API}/events/${id}/availability`, { tags: { name: 'b_availability' } });
  if (availability.status !== 200) return;
  const seats = [];
  for (const section of availability.json('sections')) {
    for (const row of section.rows || []) {
      for (const seat of row.seats) {
        if (seat.status === 'AVAILABLE') seats.push(seat.id);
      }
    }
  }
  if (seats.length === 0) return;
  const res = http.post(`${API}/events/${id}/bookings`,
      JSON.stringify({ seatIds: [pick(seats)] }),
      { headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${pick(data.tokens)}` },
        tags: { name: 'b_booking' },
        responseCallback: http.expectedStatuses(201, 409, 402) });
  if (res.status === 409) bConflict.add(1);
  check(res, { 'b booking 201/409/402': (r) => [201, 409, 402].includes(r.status) });
}

export function aSpike(data) {
  // the on-sale shape: refresh the map, grab whatever looks free
  const availability = http.get(`${API}/events/${A_EVENT}/availability`, {
    tags: { name: 'a_availability' },
    // 429 = the per-tenant budget shedding A's own stampede (S11) — count it, it isn't a failure
    responseCallback: http.expectedStatuses(200, 429),
  });
  if (availability.status === 429) { aShed.add(1); return; }
  if (availability.status !== 200) return;
  const seats = [];
  const anySeats = [];
  for (const section of availability.json('sections')) {
    for (const row of section.rows || []) {
      for (const seat of row.seats) {
        anySeats.push(seat.id);
        if (seat.status === 'AVAILABLE') seats.push(seat.id);
      }
    }
  }
  if (seats.length === 0 && anySeats.length > 0) {
    // sold out — and the crowd does NOT leave: stale tabs, F5, and bots keep
    // firing at grey seats. These fail fast (no charge to pace them), which
    // makes the sold-out phase HARSHER on the substrate than the selling phase.
    seats.push(pick(anySeats));
  }
  if (seats.length === 0) return;
  const res = http.post(`${API}/events/${A_EVENT}/bookings`,
      JSON.stringify({ seatIds: [pick(seats)] }),
      { headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${pick(data.tokens)}` },
        tags: { name: 'a_booking' },
        responseCallback: http.expectedStatuses(201, 409, 402, 429) });
  if (res.status === 201) aBooked.add(1);
  else if (res.status === 409) aConflict.add(1);
  else if (res.status === 429) aShed.add(1);
}
