// ---------------------------------------------------------------------------
// THE flash sale: USERS people arrive within RAMP seconds and fight over SEATS.
//
// Each virtual user (VU) is one logged-in person making the whole journey once:
//
//   join waiting room -> wait to be admitted -> load the seat map
//     -> book 2 random free seats -> wait for the hold
//        (someone was faster? reload the map and try other seats, up to 5 times)
//     -> pay (10% use a card that gets declined) -> wait for the outcome
//
// USERS=5000 SEATS=500 RAMP=10 WAITING_ROOM=on k6 run flash-sale-spike.js
//
// WAITING_ROOM=off sells the same seats WITHOUT the queue: everybody reaches
// booking at once. Compare the two to see what the waiting room buys.
// ---------------------------------------------------------------------------
import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';
import { Counter, Trend } from 'k6/metrics';
import { GATEWAY, as, createShow, login, pause, track, uuid } from './lib/flashseat.js';

const USERS = Number(__ENV.USERS || 5000);
const SEATS = Number(__ENV.SEATS || 500);
const RAMP = Number(__ENV.RAMP || 10);
const WAITING_ROOM = (__ENV.WAITING_ROOM || 'on') === 'on';
const DECLINED_SHARE = Number(__ENV.DECLINED_SHARE || 0.1);
const SEATS_PER_BOOKING = 2;
const MAX_ATTEMPTS = 5;

const GOOD_CARD = '4111111111111111';
const DECLINED_CARD = '4000000000000002';

// SharedArray: ONE copy in memory for all VUs. A plain array would be copied into
// every VU: 5,000 x 6 MB.
const tokens = new SharedArray('tokens', () => JSON.parse(open('/data/tokens.json')));

// How each person's journey ended: every VU adds to exactly one of these
const outcome = new Counter('flashseat_outcome');
const holdConflicts = new Counter('flashseat_hold_conflicts');
// What a customer feels: from the click to the answer, including Kafka hops
const holdTime = new Trend('flashseat_time_to_hold', true);
const confirmTime = new Trend('flashseat_time_to_confirm', true);
const queueTime = new Trend('flashseat_time_in_queue', true);

export const options = {
  scenarios: {
    sale: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '10m' },
  },
  setupTimeout: '3m',
  teardownTimeout: '3m',

  // Naming an endpoint in a threshold is also what makes k6 report it separately
  thresholds: {
    'http_req_duration{name:POST /bookings}': ['p(95)<200'],
    'http_req_duration{name:GET /seats}': ['p(99)<100'],
    'http_req_duration{name:POST /pay}': ['p(95)<200'],
    'http_req_duration{name:GET /bookings/id}': ['p(95)<200'],
    'http_req_duration{name:POST /join}': ['p(95)<200'],
    'http_req_duration{name:GET /status}': ['p(95)<200'],
    flashseat_server_errors: ['count<1'],
    'flashseat_outcome{result:confirmed}': ['count>=0'],
    'flashseat_outcome{result:declined}': ['count>=0'],
    'flashseat_outcome{result:sold_out}': ['count>=0'],
    'flashseat_outcome{result:gave_up}': ['count>=0'],
    'flashseat_outcome{result:stuck}': ['count>=0'],
    'flashseat_outcome{result:error}': ['count>=0'],
    'http_reqs{scenario:sale}': ['count>=0'],
  },
  summaryTrendStats: ['min', 'med', 'avg', 'p(95)', 'p(99)', 'max', 'count'],
};

export function setup() {
  if (tokens.length < USERS) throw new Error(`only ${tokens.length} tokens for ${USERS} users: run prepare-users.js`);
  return { showId: createShow(SEATS, WAITING_ROOM), startedAt: Date.now() };
}

export default function ({ showId }) {
  const token = tokens[exec.vu.idInTest - 1];
  sleep(Math.random() * RAMP);          // arrive some time within the ramp
  outcome.add(1, { result: journey(showId, token) });
}

function journey(showId, token) {
  let admission = null;
  if (WAITING_ROOM) {
    admission = waitInLine(showId, token);
    if (!admission) return 'error';
  }

  for (let attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
    // ---- look at the seat map, pick random free seats
    const map = track(http.get(`${GATEWAY}/api/shows/${showId}/seats`, as(token, 'GET /seats')));
    if (map.status !== 200) { pause(1); continue; }
    // This query runs in k6's Go code and returns only the ids. Turning the whole map
    // into JavaScript objects, for every user, once ate all memory of the test machine.
    const free = map.json('seats.#(status=="AVAILABLE")#.seatId') || [];
    if (free.length < SEATS_PER_BOOKING) return 'sold_out';
    const first = Math.floor(Math.random() * free.length);
    const second = (first + 1 + Math.floor(Math.random() * (free.length - 1))) % free.length;
    if (WAITING_ROOM) pause(1);         // a human needs a moment; that's also when others grab them

    // ---- book
    const clicked = Date.now();
    const created = track(http.post(`${GATEWAY}/api/bookings`,
      JSON.stringify({ showId, seatIds: [free[first], free[second]] }),
      as(token, 'POST /bookings', { 'Idempotency-Key': uuid(), 'X-Admission-Token': admission || '' })));
    if (created.status !== 202) { pause(1); continue; }
    const bookingId = created.json('id');

    const held = follow(bookingId, token, ['SEATS_HELD', 'FAILED', 'EXPIRED', 'CANCELLED'], 60);
    if (!held) return 'stuck';
    holdTime.add(Date.now() - clicked);
    if (held !== 'SEATS_HELD') { holdConflicts.add(1); continue; }   // someone was faster

    // ---- pay
    const card = Math.random() < DECLINED_SHARE ? DECLINED_CARD : GOOD_CARD;
    const paidAt = Date.now();
    let paid;
    const key = uuid();                 // ONE key for all tries of this payment: never charged twice
    for (let i = 0; i < 3; i++) {
      paid = track(http.post(`${GATEWAY}/api/bookings/${bookingId}/pay`, JSON.stringify({ cardToken: card }),
        as(token, 'POST /pay', { 'Idempotency-Key': key })));
      if (paid.status === 202) break;
      pause(1);
    }
    if (paid.status !== 202) return 'error';

    const end = follow(bookingId, token, ['CONFIRMED', 'FAILED', 'EXPIRED', 'CANCELLED'], 120);
    if (!end) return 'stuck';
    confirmTime.add(Date.now() - paidAt);
    return end === 'CONFIRMED' ? 'confirmed' : 'declined';
  }
  return 'gave_up';
}

/** Joins the queue and polls until admitted. Returns the admission token. */
function waitInLine(showId, token) {
  const joined = Date.now();
  let response;
  for (let i = 0; i < 5; i++) {
    response = track(http.post(`${GATEWAY}/api/waiting-room/${showId}/join`, '{}', as(token, 'POST /join')));
    if (response.status === 200) break;
    pause(1);
  }
  while (Date.now() - joined < 8 * 60 * 1000) {
    if (response.status === 200 && response.json('state') === 'ADMITTED') {
      queueTime.add(Date.now() - joined);
      return response.json('admissionToken');
    }
    pause(3);
    response = track(http.get(`${GATEWAY}/api/waiting-room/${showId}/status`, as(token, 'GET /status')));
  }
  return null;
}

/** Polls a booking until it reaches one of the statuses; null when it takes too long. */
function follow(bookingId, token, statuses, seconds) {
  const deadline = Date.now() + seconds * 1000;
  while (Date.now() < deadline) {
    pause(0.5);
    const response = track(http.get(`${GATEWAY}/api/bookings/${bookingId}`, as(token, 'GET /bookings/id')));
    if (response.status === 200 && statuses.includes(response.json('status'))) return response.json('status');
  }
  return null;
}

// After the last user left: give the saga time to finish, then read the final seat map
export function teardown({ showId }) {
  const admin = login('admin1');
  for (let i = 0; i < 60; i++) {
    const map = http.get(`${GATEWAY}/api/shows/${showId}/seats`, as(admin, 'setup'));
    if (map.status === 200 && (map.json('held') === 0 || i === 59)) {
      console.log(`final seat map: ${map.json('booked')} booked, ${map.json('held')} held, ${map.json('available')} available`);
      return;
    }
    sleep(1);
  }
}

// The summary as JSON for dev.ps1 (which adds the SQL audit) plus a short console report
export function handleSummary(data) {
  const metric = (name) => (data.metrics[name] ? data.metrics[name].values : {});
  const trend = (name) => {
    const v = metric(name);
    return v.count ? { count: v.count, med: v.med, p95: v['p(95)'], p99: v['p(99)'], max: v.max } : null;
  };
  const count = (name) => metric(name).count || 0;
  const result = {
    scenario: 'flash-sale-spike', finishedAt: new Date().toISOString(), showId: data.setup_data.showId,
    users: USERS, seats: SEATS, rampSeconds: RAMP, waitingRoom: WAITING_ROOM,
    requests: count('http_reqs{scenario:sale}'),
    // Average over the whole test, setup included; Prometheus has the peak (dev.ps1 adds it)
    serverErrors: count('flashseat_server_errors'), rateLimited: count('flashseat_rate_limited'),
    holdConflicts: count('flashseat_hold_conflicts'),
    outcomes: Object.fromEntries(['confirmed', 'declined', 'sold_out', 'gave_up', 'stuck', 'error']
      .map((r) => [r, count(`flashseat_outcome{result:${r}}`)])),
    latencyMs: Object.fromEntries(['POST /join', 'GET /status', 'GET /seats', 'POST /bookings', 'GET /bookings/id', 'POST /pay']
      .map((n) => [n, trend(`http_req_duration{name:${n}}`)])),
    customerMs: {
      timeInQueue: trend('flashseat_time_in_queue'),
      clickToHold: trend('flashseat_time_to_hold'),
      payToConfirmed: trend('flashseat_time_to_confirm'),
    },
  };
  const row = ([name, t]) => (t ? `  ${name.padEnd(18)} n=${String(t.count).padEnd(7)} med=${t.med.toFixed(0)}ms  p95=${t.p95.toFixed(0)}ms  p99=${t.p99.toFixed(0)}ms  max=${t.max.toFixed(0)}ms` : `  ${name.padEnd(18)} -`);
  return {
    '/results/last-run.json': JSON.stringify(result, null, 2),
    stdout: [
      '', `Flash sale: ${USERS} users, ${SEATS} seats, waiting room ${WAITING_ROOM ? 'on' : 'off'} (show ${result.showId})`,
      `  outcomes: ${JSON.stringify(result.outcomes)}`,
      `  requests=${result.requests}  5xx/no answer=${result.serverErrors}  429=${result.rateLimited}  hold conflicts=${result.holdConflicts}`,
      ...Object.entries(result.latencyMs).map(row), ...Object.entries(result.customerMs).map(row), '',
    ].join('\n'),
  };
}
