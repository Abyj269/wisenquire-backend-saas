// L2 (plan §6 Phase 0.5): 30 lead creates a minute, plus list pages of 15 / 50 / 100, by branch managers of t01-t05.
// Also used for the noisy-neighbour check: run once alone, once while the L6 broadcast is sending (run-baseline.sh).
import { check } from 'k6';
import exec from 'k6/execution';
import { byPersona, loginPool, get, post, checkLeads, pick } from '../lib/common.js';

const DURATION = __ENV.L2_DURATION || '5m';

export const options = {
  setupTimeout: '10m',
  scenarios: {
    creates: { executor: 'constant-arrival-rate', exec: 'create', rate: 30, timeUnit: '1m', duration: DURATION, preAllocatedVUs: 5, maxVUs: 20 },
    lists: { executor: 'constant-arrival-rate', exec: 'list', rate: 60, timeUnit: '1m', duration: DURATION, preAllocatedVUs: 5, maxVUs: 20 },
  },
  thresholds: {
    'http_req_duration{name:lead-create}': ['p(95)<500'],
    'http_req_duration{name:lead-list}': ['p(95)<300'],
    http_req_failed: ['rate<0.005'],
    isolation_violations: ['count==0'],
  },
};

export function setup() {
  const pool = loginPool(byPersona('BRANCH_MGR', ['t01', 't02', 't03', 't04', 't05']), 20);
  // Each branch's lead source (the company's default sources).
  for (const s of pool) {
    const b = s.profile.allowedBranches[0];
    s.companyId = b.companyId;
    s.branchId = b.id;
    const src = get(`/settings/sources?companyId=${s.companyId}`, s.token, { name: 'setup' }, s.ip);
    s.sourceId = src.status === 200 && src.json().length ? src.json()[0].id : null;
  }
  return { pool: pool.filter(s => s.sourceId) };
}

export function create(data) {
  const s = data.pool[exec.scenario.iterationInTest % data.pool.length];
  const phone = '+9198' + String(10000000 + Math.floor(Math.random() * 89999999));
  const r = post('/leads', { companyId: s.companyId, branchId: s.branchId, firstName: 'Perf L2', phone, sourceId: s.sourceId },
    s.token, { name: 'lead-create' }, s.ip);
  check(r, { 'create 2xx': x => x.status === 200 || x.status === 201 });
}

export function list(data) {
  const s = pick(data.pool);
  const size = pick([15, 50, 100]);
  const r = get(`/leads?companyId=${s.companyId}&branchId=${s.branchId}&page=0&size=${size}`, s.token, { name: 'lead-list', size: String(size) }, s.ip);
  if (check(r, { 'list 200': x => x.status === 200 })) checkLeads(s, r.json('content'));
}
