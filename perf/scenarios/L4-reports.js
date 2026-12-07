// L4 (plan §6 Phase 0.5): the 6 /reports/* plus /leads/metrics over 30 / 90 / 365 days, large tenant (t01).
// Dates are days in the company's timezone (Asia/Kolkata for t01).
import { check } from 'k6';
import { byPersona, loginPool, get, pick, companyOf } from '../lib/common.js';

const REPORTS = ['customers', 'staff-performance', 'lead-sources', 'branches', 'response-time', 'revenue-forecast'];
const SPANS = [30, 90, 365];

export const options = {
  setupTimeout: '5m',
  scenarios: {
    reports: { executor: 'constant-vus', vus: Number(__ENV.L4_VUS || 5), duration: __ENV.L4_DURATION || '4m' },
  },
  thresholds: {
    'http_req_duration{span:365}': ['p(95)<2000'],
    http_req_failed: ['rate<0.005'],
  },
};

function day(offset) {
  const d = new Date(Date.now() + 5.5 * 3600 * 1000 - offset * 86400 * 1000); // India day
  return d.toISOString().slice(0, 10);
}

export function setup() {
  const pool = loginPool(byPersona('ORG_ADMIN', ['t01']), 1).concat(loginPool(byPersona('COMPANY_MGR', ['t01']), 2));
  for (const s of pool) s.companyId = companyOf(s);
  return { pool };
}

export default function (data) {
  const s = pick(data.pool);
  const span = pick(SPANS);
  const from = day(span), to = day(0);
  for (const name of REPORTS) {
    const r = get(`/reports/${name}?companyId=${s.companyId}&fromDate=${from}&toDate=${to}`, s.token, { name: `report-${name}`, span: String(span) }, s.ip);
    check(r, { 'report 200': x => x.status === 200 });
  }
  const m = get(`/leads/metrics?companyId=${s.companyId}&fromDate=${from}&toDate=${to}`, s.token, { name: 'lead-metrics', span: String(span) }, s.ip);
  check(m, { 'metrics 200': x => x.status === 200 });
}
