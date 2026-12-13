// ---------------------------------------------------------------------------
// The impatient customer (or a flaky mobile network): the SAME request, with
// the SAME Idempotency-Key, sent 10 times at the same moment.
//
// 50 users each do this for "create booking" and then for "pay". Every copy
// must get the same answer: ONE booking, ONE payment. Unlike the load test,
// every check here is a hard requirement: one failure fails the run.
// ---------------------------------------------------------------------------
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';
import { GATEWAY, as, createShow, pause, uuid } from './lib/flashseat.js';

const COPIES = 10;
const USERS = 50;
const tokens = new SharedArray('tokens', () => JSON.parse(open('/data/tokens.json')));

export const options = {
  scenarios: { retry: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '3m' } },
  batch: COPIES,
  batchPerHost: COPIES,
  thresholds: { checks: ['rate==1'] },
};

export function setup() {
  const showId = createShow(100, false);
  const seats = http.get(`${GATEWAY}/api/shows/${showId}/seats`, as(tokens[0], 'setup')).json('seats');
  return { showId, seatIds: seats.map((seat) => seat.seatId) };
}

export default function ({ showId, seatIds }) {
  const me = exec.vu.idInTest - 1;
  const token = tokens[me];
  const mine = seatIds.slice(me * 2, me * 2 + 2);   // own seats: this test is about retries, not contention

  const created = tenTimes(`${GATEWAY}/api/bookings`, { showId, seatIds: mine }, token);
  const ids = new Set(created.filter((r) => r.status === 202).map((r) => r.json('id')));
  check(created, {
    'create: no 5xx': (all) => all.every((r) => r.status > 0 && r.status < 500),
    'create: exactly one booking': () => ids.size === 1,
  });
  const bookingId = [...ids][0];
  if (!await_(bookingId, token, 'SEATS_HELD')) return;

  const paid = tenTimes(`${GATEWAY}/api/bookings/${bookingId}/pay`, { cardToken: '4111111111111111' }, token);
  check(paid, { 'pay: no 5xx': (all) => all.every((r) => r.status > 0 && r.status < 500) });
  await_(bookingId, token, 'CONFIRMED');

  const list = http.get(`${GATEWAY}/api/bookings/me?size=50`, as(token, 'GET /me')).json();
  const forShow = Object.values(list).find(Array.isArray).filter((b) => b.showId === showId);
  check(forShow, { 'the user has one booking for this show': (all) => all.length === 1 });
}

function tenTimes(url, body, token) {
  const params = as(token, 'same key x10', { 'Idempotency-Key': uuid() });
  return http.batch(Array.from({ length: COPIES }, () => ['POST', url, JSON.stringify(body), params]));
}

function await_(bookingId, token, wanted) {
  let status = null;
  for (let i = 0; i < 60 && status !== wanted; i++) {
    pause(0.5);
    const response = http.get(`${GATEWAY}/api/bookings/${bookingId}`, as(token, 'GET /bookings/id'));
    if (response.status === 200) status = response.json('status');
  }
  return check(status, { [`booking reaches ${wanted}`]: (s) => s === wanted });
}
