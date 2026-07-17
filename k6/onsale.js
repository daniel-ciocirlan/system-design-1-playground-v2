// THE SPIKE — everyone arrives at 10:00, for one event. This is not a pass/fail
// profile; it is the boss fight's measuring stick: run it at 1, 2, 4 replicas
// and read throughput / p99 / outcome mix per rung. Bookings mostly LOSE (409:
// the crowd outnumbers the seats) — that is correct behavior under a rush; what
// must never appear is a 5xx or an oversell.
//
//   ./labs/s8/drop_event.sh                    # create the target first
//   K6_SCRIPT=onsale.js K6_DURATION=90s SPIKE_RPS=150 \
//     docker compose --profile load run --rm k6

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const API = `${BASE_URL}/v1`;
const DURATION = __ENV.DURATION || '90s';
const SPIKE_RPS = Number(__ENV.SPIKE_RPS || 150);
const LOGIN_POOL = Number(__ENV.LOGIN_POOL || 40);

const booked = new Counter('spike_booked');
const conflicts = new Counter('spike_conflict');
const soldOut = new Counter('spike_sold_out');

export const options = {
  scenarios: {
    // the arrival wave: everyone hits the same drop, ramping to the full rate fast
    onsale: {
      executor: 'ramping-arrival-rate',
      exec: 'rush',
      startRate: 10, timeUnit: '1s',
      preAllocatedVUs: 100, maxVUs: Number(__ENV.MAX_VUS || 400),
      stages: [
        { target: SPIKE_RPS, duration: '15s' },   // the doors open
        { target: SPIKE_RPS, duration: DURATION }, // sustained crush
      ],
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  // the arena stops replicas on purpose; give setup room to ride out slow fails
  setupTimeout: '120s',
};

export function setup() {
  const tokens = [];
  for (let i = 1; i <= LOGIN_POOL; i++) {
    // retry: the arena stops replicas on purpose, and a login fired in the seconds
    // after a stop can catch a dying connection — a real client would just retry
    let res = null;
    for (let attempt = 0; attempt < 3 && (res === null || res.status !== 200); attempt++) {
      res = http.post(`${API}/auth/login`,
          JSON.stringify({ email: `customer${i}@example.com`, password: 'demo' }),
          { headers: { 'Content-Type': 'application/json' }, tags: { name: 'login' },
            timeout: '10s' });
    }
    if (res.status !== 200) fail(`login failed after retries (${res.status})`);
    tokens.push(res.json('token'));
  }
  // find the drop by name — the one event everyone is here for
  let drop = null, cursor = null;
  do {
    const page = http.get(`${API}/events?limit=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`);
    for (const e of page.json('items')) if (e.name === 'THE DROP') drop = e.id;
    cursor = page.json('nextCursor');
  } while (!drop && cursor);
  if (!drop) fail('no THE DROP event — run ./labs/s8/drop_event.sh first');
  console.log(`setup: ${tokens.length} buyers ready, target event ${drop}`);
  return { drop, tokens };
}

export function rush(data) {
  const token = data.tokens[Math.floor(Math.random() * data.tokens.length)];

  // what everyone does at 10:00: load the map, grab something, try to pay
  const availability = http.get(`${API}/events/${data.drop}/availability`,
      { tags: { name: 'spike_availability' } });
  check(availability, { 'availability 200': (r) => r.status === 200 });
  if (availability.status !== 200) return;

  const seats = [];
  const standing = [];
  for (const section of availability.json('sections')) {
    if (section.kind === 'STANDING') {
      if (section.standing && section.standing.remaining > 0) standing.push(section.id);
      continue;
    }
    for (const row of section.rows) {
      for (const seat of row.seats) {
        if (seat.status === 'AVAILABLE') seats.push(seat.id);
      }
    }
  }

  let payload;
  if (seats.length > 0 && Math.random() < 0.7) {
    payload = { seatIds: [seats[Math.floor(Math.random() * seats.length)]] };
  } else if (standing.length > 0) {
    payload = { standing: [{ sectionId: standing[Math.floor(Math.random() * standing.length)], quantity: 1 }] };
  } else {
    soldOut.add(1);
    return; // the drop is gone — the rush is over for this buyer
  }

  const res = http.post(`${API}/events/${data.drop}/bookings`, JSON.stringify(payload), {
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
    tags: { name: 'spike_booking' },
    responseCallback: http.expectedStatuses(201, 409, 402),
  });
  if (res.status === 201) booked.add(1);
  else if (res.status === 409) conflicts.add(1);
  check(res, { 'booking 201/409/402': (r) => [201, 409, 402].includes(r.status) });
}
