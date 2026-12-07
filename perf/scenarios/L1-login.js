// L1 (plan §6 Phase 0.5): 50 logins a minute (password + emailed code) plus an authenticated GET /auth/profile.
// Users rotate through every seeded persona, so no user logs in twice within a minute (login-code limit).
import { check } from 'k6';
import exec from 'k6/execution';
import { personas, login, clientIp, get } from '../lib/common.js';

export const options = {
  scenarios: {
    logins: { executor: 'constant-arrival-rate', rate: Number(__ENV.L1_RATE || 50), timeUnit: '1m', duration: __ENV.L1_DURATION || '5m',
      preAllocatedVUs: 10, maxVUs: 40 },
  },
  thresholds: {
    'http_req_duration{name:login}': ['p(95)<500'],
    'http_req_duration{name:profile}': ['p(95)<300'],
    http_req_failed: ['rate<0.005'],
  },
};

export default function () {
  const i = exec.scenario.iterationInTest;
  const user = personas[i % personas.length];
  const s = login(user.email, clientIp(i));
  if (!s) return;
  for (let k = 0; k < 3; k++) check(get('/auth/profile', s.token, { name: 'profile' }, s.ip), { 'profile 200': r => r.status === 200 });
}
