// Baseline load profile — the measurement backbone for every later station.
// Read paths (event list, event detail, availability) at a steady browse rate,
// plus a modest AUTHENTICATED booking rate through the full checkout (claim ->
// gateway charge -> settle). Reports p50/p95/p99 latency per path and throughput.
//
// Latency budget: the payment gateway adds a PINNED 100ms to every booking
// (payment-sim, deterministic — a lab control). Booking thresholds are written as
// gateway + our-work so the decomposition stays visible:
//   create_booking p95 < 100 (gateway) + 150 (ours) = 250ms
//
// Run via compose:  docker compose --profile load run --rm k6
// Or locally:       k6 run k6/baseline.js  (BASE_URL defaults to localhost:8080)

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const API = `${BASE_URL}/v1`;   // all consumer routes are versioned
const DURATION = __ENV.DURATION || '2m';
const BROWSE_RPS = Number(__ENV.BROWSE_RPS || 20);
const BOOKING_RPS = Number(__ENV.BOOKING_RPS || 5);
const LOGIN_POOL = Number(__ENV.LOGIN_POOL || 25);

// Bookings that lose against current state (seat got sold first) are correct
// behavior, not errors — they get their own counters. Declines shouldn't happen
// at baseline (sim decline rate is 0) but are counted in case the knob is set.
const bookingCreated = new Counter('booking_created');
const bookingConflict = new Counter('booking_conflict');
const bookingDeclined = new Counter('booking_declined');
const bookingSoldOut = new Counter('booking_skipped_sold_out');

export const options = {
  scenarios: {
    browse: {
      executor: 'constant-arrival-rate',
      exec: 'browse',
      rate: BROWSE_RPS,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 30,
      maxVUs: 100,
    },
    book: {
      executor: 'constant-arrival-rate',
      exec: 'book',
      rate: BOOKING_RPS,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 15,
      maxVUs: 50,
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'http_req_duration{name:list_events}': ['p(95)<500'],
    'http_req_duration{name:event_detail}': ['p(95)<500'],
    'http_req_duration{name:availability}': ['p(95)<800'],
    // login = PBKDF2 (~50ms deliberate work) + overhead
    'http_req_duration{name:login}': ['p(95)<500'],
    // booking = 100ms pinned gateway latency + 150ms budget for our work
    'http_req_duration{name:create_booking}': ['p(95)<250'],
    http_req_failed: ['rate<0.01'],
  },
};

export function setup() {
  // log in a pool of seeded customers; VUs share these tokens.
  // why: the baseline authenticates from day one so auth cost is inside every
  // number this course ever compares against.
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

  const res = http.get(`${API}/events?limit=100`, { tags: { name: 'list_events' } });
  if (res.status !== 200) {
    fail(`GET /v1/events returned ${res.status} — is the app up?`);
  }
  const onSale = res.json('items').filter((e) => e.status === 'ON_SALE');
  if (onSale.length === 0) {
    fail('no ON_SALE events found — run `./gradlew seed` first');
  }
  console.log(`setup: ${tokens.length} customers logged in, ${onSale.length} events on sale`);
  return { eventIds: onSale.map((e) => e.id), tokens };
}

function randomEvent(data) {
  return data.eventIds[Math.floor(Math.random() * data.eventIds.length)];
}

function randomToken(data) {
  return data.tokens[Math.floor(Math.random() * data.tokens.length)];
}

export function browse(data) {
  const list = http.get(`${API}/events?limit=20`, { tags: { name: 'list_events' } });
  check(list, { 'list 200': (r) => r.status === 200 });

  const id = randomEvent(data);
  const detail = http.get(`${API}/events/${id}`, { tags: { name: 'event_detail' } });
  check(detail, { 'detail 200': (r) => r.status === 200 });

  const availability = http.get(`${API}/events/${id}/availability`, {
    tags: { name: 'availability' },
  });
  check(availability, { 'availability 200': (r) => r.status === 200 });
}

export function book(data) {
  const id = randomEvent(data);
  const availability = http.get(`${API}/events/${id}/availability`, {
    tags: { name: 'availability' },
  });
  if (availability.status !== 200) {
    return;
  }

  // collect available seat ids and standing sections with room
  const seats = [];
  const standingSections = [];
  for (const section of availability.json('sections')) {
    if (section.kind === 'STANDING') {
      if (section.standing && section.standing.remaining > 0) {
        standingSections.push(section.id);
      }
      continue;
    }
    for (const row of section.rows) {
      for (const seat of row.seats) {
        if (seat.status === 'AVAILABLE') {
          seats.push(seat.id);
        }
      }
    }
  }

  // ~30% standing tickets where possible, seats otherwise
  let payload;
  if (standingSections.length > 0 && (seats.length === 0 || Math.random() < 0.3)) {
    const sectionId = standingSections[Math.floor(Math.random() * standingSections.length)];
    payload = { standing: [{ sectionId, quantity: 1 + Math.floor(Math.random() * 2) }] };
  } else if (seats.length > 0) {
    const count = Math.min(1 + Math.floor(Math.random() * 2), seats.length);
    const seatIds = [];
    while (seatIds.length < count) {
      const candidate = seats[Math.floor(Math.random() * seats.length)];
      if (!seatIds.includes(candidate)) {
        seatIds.push(candidate);
      }
    }
    payload = { seatIds };
  } else {
    bookingSoldOut.add(1);
    return;
  }

  const res = http.post(
    `${API}/events/${id}/bookings`,
    JSON.stringify(payload),
    {
      headers: {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${randomToken(data)}`,
      },
      tags: { name: 'create_booking' },
      // 409 = lost the race for a seat, 402 = gateway declined: expected outcomes
      responseCallback: http.expectedStatuses(201, 409, 402),
    },
  );
  if (res.status === 201) {
    bookingCreated.add(1);
  } else if (res.status === 409) {
    bookingConflict.add(1);
  } else if (res.status === 402) {
    bookingDeclined.add(1);
  }
  check(res, { 'booking 201/409/402': (r) => [201, 409, 402].includes(r.status) });
}
