// Conflict demo — deliberately contended booking, for showing the 409 path on camera.
//
// Why the baseline never 409s: it books random seats out of ~47k available at 5 rps —
// the chance of two VUs picking the same seat in the same instant is ~zero. A 409
// requires contention, so this script manufactures it: ONE event, a FIXED pool of
// ~30 seats chosen once at setup, every VU booking randomly from that same pool.
// The first ~30 attempts win (201); everything after collides (409 SEAT_ALREADY_SOLD).
//
// Run: docker compose --profile load run --rm k6 run /scripts/conflict.js
//      (DURATION=10s to shorten)
//
// NOTE: this demonstrates the *detected* race — one transaction commits before the
// other's check. Crank the rate high enough and you will start minting the
// UNdetected race (both checks pass before either write): the S0 double-sell.
// That demo belongs to station S2 — check with labs/s2/anomalies.sql when it exists.

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const DURATION = __ENV.DURATION || '15s';
const POOL_SIZE = Number(__ENV.POOL_SIZE || 30);

const bookingCreated = new Counter('booking_created');
const bookingConflict = new Counter('booking_conflict');

export const options = {
  scenarios: {
    contend: {
      executor: 'constant-arrival-rate',
      rate: Number(__ENV.RATE || 20),
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 30,
      maxVUs: 60,
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    http_req_failed: ['rate<0.01'], // 409 is an expected status here, not a failure
  },
};

export function setup() {
  const login = http.post(`${BASE_URL}/auth/login`,
      JSON.stringify({ email: 'customer1@example.com', password: 'demo' }),
      { headers: { 'Content-Type': 'application/json' } });
  if (login.status !== 200) {
    fail(`login failed (${login.status}) — run ./gradlew seed first`);
  }
  const token = login.json('token');

  const res = http.get(`${BASE_URL}/events?limit=100`);
  if (res.status !== 200) {
    fail(`GET /events returned ${res.status} — is the app up?`);
  }
  const onSale = res.json('items').filter((e) => e.status === 'ON_SALE');
  for (const event of onSale) {
    const availability = http.get(`${BASE_URL}/events/${event.id}/availability`);
    const seats = [];
    for (const section of availability.json('sections')) {
      if (section.kind !== 'SEATED') continue;
      for (const row of section.rows) {
        for (const seat of row.seats) {
          if (seat.status === 'AVAILABLE') seats.push(seat.id);
        }
      }
    }
    if (seats.length >= POOL_SIZE) {
      console.log(`contending over ${POOL_SIZE} seats of event ${event.id} (${event.name})`);
      return { eventId: event.id, seats: seats.slice(0, POOL_SIZE), token };
    }
  }
  fail('no ON_SALE event with enough available seats — run ./gradlew seed');
}

export default function (data) {
  const seatId = data.seats[Math.floor(Math.random() * data.seats.length)];
  const res = http.post(
    `${BASE_URL}/events/${data.eventId}/bookings`,
    JSON.stringify({ seatIds: [seatId] }),
    {
      headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${data.token}` },
      tags: { name: 'create_booking' },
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
