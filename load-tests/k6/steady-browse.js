// ---------------------------------------------------------------------------
// Read-only traffic at a FIXED rate: people browsing events and seat maps.
//
// Why "constant-arrival-rate" (an OPEN model) and not a fixed number of users?
// With fixed users, a slow server makes each user wait, so k6 sends LESS: the
// test goes easy on the server exactly when it struggles ("coordinated
// omission") and latency looks better than it is. Here k6 starts RATE requests
// every second no matter what. Requests it couldn't start in time are reported
// as "dropped".
//
//   RATE=300 DURATION=60 k6 run steady-browse.js
// ---------------------------------------------------------------------------
import http from 'k6/http';
import { SharedArray } from 'k6/data';
import { GATEWAY, as, createShow, track } from './lib/flashseat.js';

const RATE = Number(__ENV.RATE || 300);
const tokens = new SharedArray('tokens', () => JSON.parse(open('/data/tokens.json')));

export const options = {
  scenarios: {
    browse: {
      executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: `${__ENV.DURATION || 60}s`,
      preAllocatedVUs: Math.ceil(RATE / 2), maxVUs: RATE * 2,
    },
  },
  thresholds: {
    'http_req_duration{name:GET /seats}': ['p(99)<100'],
    'http_req_duration{name:GET /events}': ['p(99)<100'],
    flashseat_server_errors: ['count<1'],
  },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max', 'count'],
};

export function setup() {
  return { showId: createShow(Number(__ENV.SEATS || 500), false) };
}

export default function ({ showId }) {
  // A random user per request: the rate limit is per user, real browsing is spread over many
  const token = tokens[Math.floor(Math.random() * tokens.length)];
  if (Math.random() < 0.8) {
    track(http.get(`${GATEWAY}/api/shows/${showId}/seats`, as(token, 'GET /seats')));
  } else {
    track(http.get(`${GATEWAY}/api/events`, as(token, 'GET /events')));
  }
}

export function handleSummary(data) {
  const value = (name, key) => (data.metrics[name] ? data.metrics[name].values[key] : 0) || 0;
  const line = (name) => {
    const v = data.metrics[`http_req_duration{name:${name}}`].values;
    return `  ${name.padEnd(12)} n=${v.count}  med=${v.med.toFixed(1)}ms  p95=${v['p(95)'].toFixed(1)}ms  p99=${v['p(99)'].toFixed(1)}ms  max=${v.max.toFixed(0)}ms`;
  };
  return {
    '/results/last-browse.json': JSON.stringify(data.metrics, null, 2),
    stdout: [`\nBrowse: ${RATE} requests/s asked`, line('GET /seats'), line('GET /events'),
      `  dropped=${value('dropped_iterations', 'count')}  5xx/no answer=${value('flashseat_server_errors', 'count')}  429=${value('flashseat_rate_limited', 'count')}`, ''].join('\n'),
  };
}
