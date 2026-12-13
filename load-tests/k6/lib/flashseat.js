// ---------------------------------------------------------------------------
// Shared by all k6 scripts: addresses, tokens, small API helpers, show setup.
//
// k6 runs in a container INSIDE the compose network, so it calls
// "api-gateway:8080" directly. Going through localhost would also measure
// Docker Desktop's port forwarding on Windows, not just FlashSeat.
// ---------------------------------------------------------------------------
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';

export const GATEWAY = __ENV.GATEWAY_URL || 'http://api-gateway:8080';
export const KEYCLOAK = __ENV.KEYCLOAK_URL || 'http://keycloak:8080';

// What "failed" means here. A 409 (seats gone) or a 429 (rate limit) is
// FlashSeat doing its job; a 5xx or no answer at all (status 0) is not.
export const serverErrors = new Counter('flashseat_server_errors');
export const rateLimited = new Counter('flashseat_rate_limited');

/** Records the outcome of one response and hands the response back. */
export function track(response) {
  if (response.status === 0 || response.status >= 500) {
    serverErrors.add(1, { status: String(response.status), endpoint: response.request ? response.request.method : '' });
  } else if (response.status === 429) {
    rateLimited.add(1);
  }
  return response;
}

/** Request options. "name" groups URLs with ids in them into ONE metric per endpoint. */
export function as(token, name, extraHeaders = {}) {
  return {
    headers: {
      Authorization: `Bearer ${token}`, 'Content-Type': 'application/json',
      ...extraHeaders,
    },
    tags: { name },
    timeout: '30s',
  };
}

/** Sleeps "seconds" +/- 50%, so thousands of users don't poll in lockstep. */
export function pause(seconds) {
  sleep(seconds * (0.5 + Math.random()));
}

/** Random RFC 4122 v4 UUID. Not for secrets: just an Idempotency-Key. */
export function uuid() {
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = Math.floor(Math.random() * 16);
    return (c === 'x' ? r : (r % 4) + 8).toString(16);
  });
}

/** Password grant with the dev-only client; used for admin1 / organizer1 in setup(). */
export function login(username) {
  const response = http.post(`${KEYCLOAK}/realms/flashseat/protocol/openid-connect/token`, {
    grant_type: 'password', client_id: 'flashseat-dev', username, password: 'password',
  }, { tags: { name: 'setup' } });
  if (response.status !== 200) throw new Error(`login ${username}: ${response.status} ${response.body}`);
  return response.json('access_token');
}

function create(path, token, body) {
  const response = http.post(`${GATEWAY}${path}`, JSON.stringify(body), as(token, 'setup'));
  if (response.status >= 300) throw new Error(`POST ${path}: ${response.status} ${response.body}`);
  return response.json();
}

/**
 * Creates venue + event + show through the gateway, like a real organizer, and
 * waits until inventory has opened the seats (show.created over Kafka).
 * @param seats      a multiple of 25 (rows of 25 seats, up to 30 rows per section)
 * @param highDemand true = the waiting room guards POST /api/bookings
 */
export function createShow(seats, highDemand) {
  const admin = login('admin1');
  const organizer = login('organizer1');

  const letters = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ';
  const label = (i) => (i < 26 ? letters[i] : letters[Math.floor(i / 26) - 1] + letters[i % 26]);
  const rows = Array.from({ length: Math.ceil(seats / 25) }, (_, i) => label(i));
  const sections = [];
  for (let i = 0; i < rows.length; i += 30) {
    sections.push({ name: `Section ${sections.length + 1}`, rowLabels: rows.slice(i, i + 30), seatsPerRow: 25 });
  }

  const venue = create('/api/venues', admin, { name: 'Load Test Hall', city: 'Mumbai', address: 'k6', sections });
  const event = create('/api/events', organizer, {
    title: 'k6 load test', description: 'Created by load-tests/k6', category: 'MOVIE',
  });
  const hours = (h) => new Date(Date.now() + h * 3600 * 1000).toISOString().replace(/\.\d+Z$/, 'Z');
  const show = create(`/api/events/${event.id}/shows`, organizer, {
    venueId: venue.id, startsAt: hours(24), saleOpensAt: hours(0), saleClosesAt: hours(23), highDemand,
    prices: venue.sections.map((s) => ({ sectionId: s.id, pricePaise: 25000 })),
  });

  for (let i = 0; i < 60; i++) {
    const map = http.get(`${GATEWAY}/api/shows/${show.id}/seats`, as(admin, 'setup'));
    if (map.status === 200 && map.json('available') === rows.length * 25) return show.id;
    sleep(1);
  }
  throw new Error(`inventory did not open the seats of show ${show.id} within 60 s`);
}
