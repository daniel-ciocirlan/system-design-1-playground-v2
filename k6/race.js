// Race harness — S2's instrument. NOT the baseline: this deliberately manufactures
// the worst case, a crowd converging on the best available seats of ONE event.
//
// Strategy: every VU loops [fetch availability -> book the FIRST available seat].
// "First available" is what real customers want, so concurrent VUs pile onto the
// SAME seat until somebody wins, then all move to the next — maximal collision, on
// purpose. (Random seat choice spreads the crowd and hides the race; see conflict.js.)
//
// After a run, inspect the damage:
//   docker compose exec -T postgres psql -U ticketing -d ticketing -f - < labs/s2/anomalies.sql
//
// Run: EVENT_ID=3 K6_DURATION=60s docker compose --profile load run --rm k6 run /scripts/race.js

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const API = `${BASE_URL}/v1`;   // all consumer routes are versioned
const DURATION = __ENV.DURATION || '60s';
const VUS = Number(__ENV.VUS || 30);
const EVENT_ID = __ENV.EVENT_ID; // optional; setup picks one if unset

const bookingCreated = new Counter('booking_created');
const seatConflict = new Counter('conflict_seat_already_sold');
const raceConflict = new Counter('conflict_booking_conflict'); // 40001/40P01 -> 409

export const options = {
  scenarios: {
    crowd: {
      executor: 'constant-vus',
      vus: VUS,
      duration: DURATION,
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    http_req_failed: ['rate<0.01'], // 409s are expected outcomes, not failures
  },
};

export function setup() {
  const login = http.post(`${API}/auth/login`,
      JSON.stringify({ email: 'customer1@example.com', password: 'demo' }),
      { headers: { 'Content-Type': 'application/json' } });
  if (login.status !== 200) {
    fail(`login failed (${login.status}) — run ./gradlew seed first`);
  }
  const token = login.json('token');

  let eventId = EVENT_ID;
  if (!eventId) {
    const res = http.get(`${API}/events?limit=100`);
    const onSale = res.json('items').filter((e) => e.status === 'ON_SALE');
    if (onSale.length === 0) fail('no ON_SALE events — seed first');
    eventId = onSale[0].id;
  }
  console.log(`racing ${VUS} VUs for the best seats of event ${eventId}`);
  return { eventId, token };
}

export default function (data) {
  const availability = http.get(`${API}/events/${data.eventId}/availability`, {
    tags: { name: 'availability' },
  });
  if (availability.status !== 200) return;

  // everyone wants the same thing: the FIRST available seat
  let seatId = null;
  outer:
  for (const section of availability.json('sections')) {
    if (section.kind !== 'SEATED') continue;
    for (const row of section.rows) {
      for (const seat of row.seats) {
        if (seat.status === 'AVAILABLE') { seatId = seat.id; break outer; }
      }
    }
  }
  if (seatId === null) return; // event sold out — the race is over

  const res = http.post(
    `${API}/events/${data.eventId}/bookings`,
    JSON.stringify({ seatIds: [seatId] }),
    {
      headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${data.token}` },
      tags: { name: 'create_booking' },
      responseCallback: http.expectedStatuses(201, 409),
    },
  );
  if (res.status === 201) bookingCreated.add(1);
  else if (res.status === 409) {
    const code = res.json('code');
    if (code === 'BOOKING_CONFLICT') raceConflict.add(1);
    else seatConflict.add(1);
  }
  check(res, { 'booking 201/409': (r) => r.status === 201 || r.status === 409 });
}
