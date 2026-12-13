// ---------------------------------------------------------------------------
// Creates N real Keycloak users and logs each one in. Writes their access
// tokens to /data/tokens.json, which the load tests read.
//
// Why real users instead of one shared token?
//   - The gateway rate-limits PER USER: one user sending 5,000 requests/s is
//     (rightly) answered with 429.
//   - The waiting room gives each USER one place in line, and an admission
//     token only works for its own user.
// So 5,000 buyers must be 5,000 identities.
//
// Why beforehand? Logging in is expensive ON PURPOSE (password hashing). In
// the test it would measure Keycloak's CPU, not FlashSeat. Real buyers are also
// mostly logged in before a sale opens.
//
//   USERS=5000 k6 run prepare-users.js
// ---------------------------------------------------------------------------
import http from 'k6/http';
import { KEYCLOAK } from './lib/flashseat.js';

const USERS = Number(__ENV.USERS || 5000);
const CLIENT = 'flashseat-loadtest';
const IMPORT_BATCH = 250;
const LOGIN_BATCH = 40;

export const options = {
  setupTimeout: '20m',
  batch: LOGIN_BATCH,          // parallel requests in one http.batch()
  batchPerHost: LOGIN_BATCH,
  vus: 1,
  iterations: 1,
};

const username = (i) => `load${String(i).padStart(5, '0')}`;

// Keycloak's own admin user, from the "master" realm. Its token lives for only
// 60 s, so a fresh one is fetched for each batch.
function adminToken() {
  const response = http.post(`${KEYCLOAK}/realms/master/protocol/openid-connect/token`, {
    grant_type: 'password', client_id: 'admin-cli',
    username: __ENV.KEYCLOAK_ADMIN_USER || 'admin', password: __ENV.KEYCLOAK_ADMIN_PASSWORD || 'admin',
  });
  if (response.status !== 200) throw new Error(`Keycloak admin login: ${response.status} ${response.body}`);
  return response.json('access_token');
}

function partialImport(body) {
  const response = http.post(`${KEYCLOAK}/admin/realms/flashseat/partialImport`,
    JSON.stringify({ ifResourceExists: 'SKIP', ...body }),   // SKIP existing users: safe to run again
    { headers: { Authorization: `Bearer ${adminToken()}`, 'Content-Type': 'application/json' }, timeout: '5m' });
  if (response.status !== 200) throw new Error(`partialImport: ${response.status} ${response.body}`);
}

export function setup() {
  // A separate client, so only load-test tokens live for 4 hours (the realm's
  // normal 15 minutes is too short for prepare + several runs). Local Keycloak only.
  partialImport({
    ifResourceExists: 'OVERWRITE',
    clients: [{
      clientId: CLIENT, enabled: true, publicClient: true, standardFlowEnabled: false,
      directAccessGrantsEnabled: true, attributes: { 'access.token.lifespan': '14400' },
    }],
  });

  for (let from = 1; from <= USERS; from += IMPORT_BATCH) {
    const users = [];
    for (let i = from; i < from + IMPORT_BATCH && i <= USERS; i++) {
      users.push({
        username: username(i), email: `${username(i)}@flashseat.dev`, emailVerified: true, enabled: true,
        firstName: 'Load', lastName: 'Test', realmRoles: ['USER'],
        credentials: [{ type: 'password', value: 'password', temporary: false }],
      });
    }
    partialImport({ users });
  }
  console.log(`${USERS} users ready; logging them in...`);

  const tokens = [];
  for (let from = 1; from <= USERS; from += LOGIN_BATCH) {
    const requests = [];
    for (let i = from; i < from + LOGIN_BATCH && i <= USERS; i++) {
      requests.push(['POST', `${KEYCLOAK}/realms/flashseat/protocol/openid-connect/token`,
        { grant_type: 'password', client_id: CLIENT, username: username(i), password: 'password' }]);
    }
    for (const response of http.batch(requests)) {
      if (response.status !== 200) throw new Error(`login: ${response.status} ${response.body}`);
      tokens.push(response.json('access_token'));
    }
  }
  return { tokens };
}

export default function () { /* all the work is in setup() */ }

// k6 scripts can't write files while running; the end-of-test summary can.
export function handleSummary(data) {
  return {
    '/data/tokens.json': JSON.stringify(data.setup_data.tokens),
    stdout: `${data.setup_data.tokens.length} tokens written (valid for 4 hours)\n`,
  };
}
