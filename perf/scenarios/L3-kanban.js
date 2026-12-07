// L3 (plan §6 Phase 0.5): the Kanban board's GET /leads?size=50 for the large tenant (t01), once per status column,
// as the board loads them (pages/leads/leads.component.ts). The planned board endpoint (module 06 S5) is measured later.
import { check } from 'k6';
import { byPersona, loginPool, get, checkLeads, pick, companyOf } from '../lib/common.js';

export const options = {
  setupTimeout: '5m',
  scenarios: {
    board: { executor: 'constant-vus', vus: Number(__ENV.L3_VUS || 10), duration: __ENV.L3_DURATION || '3m' },
  },
  thresholds: {
    'http_req_duration{name:kanban-column}': ['p(95)<300'],
    'iteration_duration': ['p(95)<3000'],
    http_req_failed: ['rate<0.005'],
    isolation_violations: ['count==0'],
  },
};

export function setup() {
  const admins = loginPool(byPersona('ORG_ADMIN', ['t01']), 1);
  const managers = loginPool(byPersona('COMPANY_MGR', ['t01']), 2);
  const pool = admins.concat(managers);
  for (const s of pool) {
    s.companyId = companyOf(s);
    const st = get(`/settings/statuses?companyId=${s.companyId}`, s.token, { name: 'setup' }, s.ip);
    s.statuses = st.status === 200 ? st.json().map(x => x.id) : [];
  }
  return { pool };
}

/** One board load: one page of 50 per status column. */
export default function (data) {
  const s = pick(data.pool);
  const columns = s.statuses.length ? s.statuses : [null];
  for (const status of columns) {
    const q = status ? `&statusId=${status}` : '';
    const r = get(`/leads?companyId=${s.companyId}${q}&page=0&size=50`, s.token, { name: 'kanban-column' }, s.ip);
    if (check(r, { 'column 200': x => x.status === 200 })) checkLeads(s, r.json('content'));
  }
}
