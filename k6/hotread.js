// Hot-read profile (S10) — the cache's home turf and its crime scene.
// A small set of HOT events takes a heavy availability/detail read rate (the
// "everyone refreshing the seat map" shape), while a background booking rate on
// the SAME events keeps the data actually changing underneath the readers.
//
// This is deliberately NOT baseline.js: the baseline spreads reads across the
// whole catalog (cold, cache-hostile); this profile concentrates them (hot,
// cache-friendly) — the difference between the two IS the argument for a cache.
//
//   docker compose --profile load run --rm -e K6_SCRIPT=hotread.js k6
//   HOT_RPS=300 BOOK_RPS=2 HOT_EVENTS=3 ...
//
// Read the summary as: availability_hot p99 + db reads (from /metrics) before
// vs after the cache — the win; and booking_conflict under a stale cache — the
// burn.

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const API = `${BASE_URL}/v1`;
const DURATION = __ENV.DURATION || '2m';
const HOT_RPS = Number(__ENV.HOT_RPS || 300);
const BOOK_RPS = Number(__ENV.BOOK_RPS || 2);
const HOT_EVENTS = Number(__ENV.HOT_EVENTS || 3);
const LOGIN_POOL = Number(__ENV.LOGIN_POOL || 10);

const bookingCreated = new Counter('booking_created');
const bookingConflict = new Counter('booking_conflict');
const bookingSoldOut = new Counter('booking_skipped_sold_out');

export const options = {
  scenarios: {
    hot: {
      executor: 'constant-arrival-rate',
      exec: 'hot',
      rate: HOT_RPS,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 50,
      maxVUs: 300,
    },
    book: {
      executor: 'constant-arrival-rate',
      exec: 'book',
      rate: BOOK_RPS,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 5,
      maxVUs: 20,
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'http_req_duration{name:availability_hot}': ['p(99)<800'],
    'http_req_duration{name:event_detail_hot}': ['p(99)<800'],
    http_req_failed: ['rate<0.01'],
  },
};

export function setup() {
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
  const onSale = res.json('items').filter((e) => e.status === 'ON_SALE');
  if (onSale.length < HOT_EVENTS) {
    fail(`need ${HOT_EVENTS} ON_SALE events, found ${onSale.length}`);
  }
  const hot = onSale.slice(0, HOT_EVENTS).map((e) => e.id);
  console.log(`setup: hot events = [${hot}] taking ${HOT_RPS} reads/s + ${BOOK_RPS} bookings/s`);
  return { hot, tokens };
}

const pick = (arr) => arr[Math.floor(Math.random() * arr.length)];

export function hot(data) {
  const id = pick(data.hot);
  // ~80% seat-map refreshes, ~20% detail — the storefront's actual read mix
  if (Math.random() < 0.8) {
    const res = http.get(`${API}/events/${id}/availability`, { tags: { name: 'availability_hot' } });
    check(res, { 'availability 200': (r) => r.status === 200 });
  } else {
    const res = http.get(`${API}/events/${id}`, { tags: { name: 'event_detail_hot' } });
    check(res, { 'detail 200': (r) => r.status === 200 });
  }
}

export function book(data) {
  const id = pick(data.hot);
  const availability = http.get(`${API}/events/${id}/availability`, {
    tags: { name: 'availability_hot' },
  });
  if (availability.status !== 200) {
    return;
  }
  const seats = [];
  for (const section of availability.json('sections')) {
    for (const row of section.rows || []) {
      for (const seat of row.seats) {
        if (seat.status === 'AVAILABLE') {
          seats.push(seat.id);
        }
      }
    }
  }
  if (seats.length === 0) {
    bookingSoldOut.add(1);
    return;
  }
  const res = http.post(
    `${API}/events/${id}/bookings`,
    JSON.stringify({ seatIds: [pick(seats)] }),
    {
      headers: {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${pick(data.tokens)}`,
      },
      tags: { name: 'create_booking' },
      // 409s are the point when the cache lies: buyers race for seats the
      // stale map still shows as free
      responseCallback: http.expectedStatuses(201, 409, 402),
    },
  );
  if (res.status === 201) {
    bookingCreated.add(1);
  } else if (res.status === 409) {
    bookingConflict.add(1);
  }
}
