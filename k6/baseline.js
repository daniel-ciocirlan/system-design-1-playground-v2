// Baseline load profile — the measurement backbone for every later station.
// Read paths (event list, event detail, availability) at a steady browse rate,
// plus a modest booking rate. Reports p50/p95/p99 latency per path and throughput.
//
// Run via compose:  docker compose --profile load run --rm k6
// Or locally:       k6 run k6/baseline.js  (BASE_URL defaults to localhost:8080)

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const DURATION = __ENV.DURATION || '2m';
const BROWSE_RPS = Number(__ENV.BROWSE_RPS || 20);
const BOOKING_RPS = Number(__ENV.BOOKING_RPS || 5);

// Bookings that lose against current state (seat got sold first) are correct
// behavior, not errors — they get their own counters.
const bookingCreated = new Counter('booking_created');
const bookingConflict = new Counter('booking_conflict');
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
    'http_req_duration{name:create_booking}': ['p(95)<800'],
    http_req_failed: ['rate<0.01'],
  },
};

export function setup() {
  const res = http.get(`${BASE_URL}/events?limit=100`, { tags: { name: 'list_events' } });
  if (res.status !== 200) {
    fail(`GET /events returned ${res.status} — is the app up?`);
  }
  const onSale = res.json('items').filter((e) => e.status === 'ON_SALE');
  if (onSale.length === 0) {
    fail('no ON_SALE events found — run `./gradlew seed` first');
  }
  return { eventIds: onSale.map((e) => e.id) };
}

function randomEvent(data) {
  return data.eventIds[Math.floor(Math.random() * data.eventIds.length)];
}

export function browse(data) {
  const list = http.get(`${BASE_URL}/events?limit=20`, { tags: { name: 'list_events' } });
  check(list, { 'list 200': (r) => r.status === 200 });

  const id = randomEvent(data);
  const detail = http.get(`${BASE_URL}/events/${id}`, { tags: { name: 'event_detail' } });
  check(detail, { 'detail 200': (r) => r.status === 200 });

  const availability = http.get(`${BASE_URL}/events/${id}/availability`, {
    tags: { name: 'availability' },
  });
  check(availability, { 'availability 200': (r) => r.status === 200 });
}

export function book(data) {
  const id = randomEvent(data);
  const availability = http.get(`${BASE_URL}/events/${id}/availability`, {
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
    payload = {
      customerName: `k6 vu-${__VU}`,
      standing: [{ sectionId, quantity: 1 + Math.floor(Math.random() * 2) }],
    };
  } else if (seats.length > 0) {
    const count = Math.min(1 + Math.floor(Math.random() * 2), seats.length);
    const seatIds = [];
    while (seatIds.length < count) {
      const candidate = seats[Math.floor(Math.random() * seats.length)];
      if (!seatIds.includes(candidate)) {
        seatIds.push(candidate);
      }
    }
    payload = { customerName: `k6 vu-${__VU}`, seatIds };
  } else {
    bookingSoldOut.add(1);
    return;
  }

  const res = http.post(
    `${BASE_URL}/events/${id}/bookings`,
    JSON.stringify(payload),
    {
      headers: { 'Content-Type': 'application/json' },
      tags: { name: 'create_booking' },
      // 409 = lost the race for a seat: expected under concurrency, not a failure
      responseCallback: http.expectedStatuses(201, 409),
    },
  );
  if (res.status === 201) {
    bookingCreated.add(1);
  } else if (res.status === 409) {
    bookingConflict.add(1);
  }
  check(res, { 'booking 201/409': (r) => r.status === 201 || r.status === 409 });
}
