// Deploy-watch profile — runs CONTINUOUSLY while deploys/migrations happen.
// Browse + book + session traffic, with one deliberate difference from baseline:
// every authenticated call handles a 401 the way a real customer's browser would —
// log in again and retry. A rolling deploy of this system wipes in-memory sessions,
// so "zero failed requests" and "everyone got logged out" can BOTH be true; this
// script proves the first and counts the second (forced_relogins).
//
//   K6_SCRIPT=deploy.js K6_DURATION=15m docker compose --profile load run --rm k6

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const API = `${BASE_URL}/v1`;
const DURATION = __ENV.DURATION || '10m';

const forcedRelogins = new Counter('forced_relogins');
const bookingCreated = new Counter('booking_created');
const bookingConflict = new Counter('booking_conflict');

export const options = {
  scenarios: {
    browse: {
      executor: 'constant-arrival-rate', exec: 'browse',
      rate: 10, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 20, maxVUs: 60,
    },
    book: {
      executor: 'constant-arrival-rate', exec: 'book',
      rate: 3, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 10, maxVUs: 40,
    },
    session: {
      executor: 'constant-arrival-rate', exec: 'whoami',
      rate: 2, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 5, maxVUs: 20,
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    // THE acceptance criterion of S7: nothing fails, ever, during the whole cycle
    http_req_failed: ['rate<0.0001'],
    checks: ['rate>0.999'],
  },
};

export function setup() {
  const res = http.get(`${API}/events?limit=100`, { tags: { name: 'list_events' } });
  if (res.status !== 200) fail(`GET /v1/events returned ${res.status} — is the stack up?`);
  const onSale = res.json('items').filter((e) => e.status === 'ON_SALE');
  if (onSale.length === 0) fail('no ON_SALE events — run ./gradlew seed');
  return { eventIds: onSale.map((e) => e.id) };
}

// each VU is one identity with one (mortal) token, module-scoped per VU
let token = null;

function myEmail() {
  return `customer${(__VU % 150) + 1}@example.com`;
}

function login(forced) {
  const res = http.post(`${API}/auth/login`,
      JSON.stringify({ email: myEmail(), password: 'demo' }),
      { headers: { 'Content-Type': 'application/json' }, tags: { name: 'login' } });
  check(res, { 'login 200': (r) => r.status === 200 });
  if (res.status === 200) {
    token = res.json('token');
    if (forced) forcedRelogins.add(1);
    return true;
  }
  return false;
}

// authenticated call with the real-client 401 dance: re-login once, retry once
function authed(method, url, body, name, expected) {
  if (!token && !login(false)) return null;
  const params = () => ({
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
    tags: { name },
    responseCallback: http.expectedStatuses(...expected, 401),
  });
  let res = method === 'GET' ? http.get(url, params()) : http.post(url, body, params());
  if (res.status === 401 && login(true)) {
    res = method === 'GET' ? http.get(url, params()) : http.post(url, body, params());
  }
  return res;
}

function randomEvent(data) {
  return data.eventIds[Math.floor(Math.random() * data.eventIds.length)];
}

export function browse(data) {
  const id = randomEvent(data);
  check(http.get(`${API}/events?limit=20`, { tags: { name: 'list_events' } }),
      { 'list 200': (r) => r.status === 200 });
  check(http.get(`${API}/events/${id}/availability`, { tags: { name: 'availability' } }),
      { 'availability 200': (r) => r.status === 200 });
}

export function whoami() {
  const res = authed('GET', `${API}/auth/me`, null, 'auth_me', [200]);
  check(res, { 'me 200 (after relogin if needed)': (r) => r !== null && r.status === 200 });
}

export function book(data) {
  const id = randomEvent(data);
  const availability = http.get(`${API}/events/${id}/availability`, { tags: { name: 'availability' } });
  if (availability.status !== 200) return;

  const seats = [];
  const standingSections = [];
  for (const section of availability.json('sections')) {
    if (section.kind === 'STANDING') {
      if (section.standing && section.standing.remaining > 0) standingSections.push(section.id);
      continue;
    }
    for (const row of section.rows) {
      for (const seat of row.seats) {
        if (seat.status === 'AVAILABLE') seats.push(seat.id);
      }
    }
  }

  let payload;
  if (standingSections.length > 0 && (seats.length === 0 || Math.random() < 0.3)) {
    const sectionId = standingSections[Math.floor(Math.random() * standingSections.length)];
    payload = { standing: [{ sectionId, quantity: 1 }] };
  } else if (seats.length > 0) {
    payload = { seatIds: [seats[Math.floor(Math.random() * seats.length)]] };
  } else {
    return;
  }

  const res = authed('POST', `${API}/events/${id}/bookings`, JSON.stringify(payload),
      'create_booking', [201, 402, 409]);
  if (res === null) return;
  if (res.status === 201) bookingCreated.add(1);
  if (res.status === 409) bookingConflict.add(1);
  check(res, { 'booking 201/409/402': (r) => [201, 409, 402].includes(r.status) });
}
