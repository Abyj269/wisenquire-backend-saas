// L7 (plan §6 Phase 0.5): mixed use by many users at once for 30 minutes, plus AI replies at 5 a second.
// Users: org admins, company managers, branch managers and OWN agents of t01-t05 (VUS, default 100: the owner's
// first-year assumption, 2026-12-06). Every list answer is checked for isolation (isolation_violations must stay 0).
import { check, sleep } from 'k6';
import exec from 'k6/execution';
import { byPersona, loginPool, get, post, checkLeads, pick, companyOf } from '../lib/common.js';

const VUS = Number(__ENV.L7_VUS || 100);
const TENANTS = ['t01', 't02', 't03', 't04', 't05'];

export const options = {
  setupTimeout: '30m',
  scenarios: {
    users: { executor: 'constant-vus', exec: 'user', vus: VUS, duration: __ENV.L7_DURATION || '30m' },
    ai: { executor: 'constant-arrival-rate', exec: 'ai', rate: Number(__ENV.L7_AI_RATE || 5), timeUnit: '1s', duration: __ENV.L7_DURATION || '30m',
      preAllocatedVUs: 20, maxVUs: 60, startTime: '30s' },
  },
  thresholds: {
    'http_req_duration{kind:read}': ['p(95)<300'],
    'http_req_duration{kind:write}': ['p(95)<500'],
    http_req_failed: ['rate<0.005'],
    isolation_violations: ['count==0'],
  },
};

export function setup() {
  const mix = [].concat(byPersona('AGENT_OWN_1', TENANTS), byPersona('AGENT_OWN_2', TENANTS), byPersona('BRANCH_MGR', TENANTS),
    byPersona('COMPANY_MGR', TENANTS), byPersona('ORG_ADMIN', TENANTS));
  const pool = loginPool(mix, Math.min(VUS, mix.length));
  for (const s of pool) {
    const b = s.profile.allowedBranches[0];
    s.companyId = b ? b.companyId : companyOf(s);
    s.branchId = b ? b.id : null;
    const src = get(`/settings/sources?companyId=${s.companyId}`, s.token, { name: 'setup' }, s.ip);
    s.sourceId = src.status === 200 && src.json().length ? src.json()[0].id : null;
  }
  return { pool, aiConversation: Number(__ENV.L7_AI_CONVERSATION || 0), aiToken: __ENV.L7_AI_EMAIL ? null : null };
}

const read = (path, s, name) => get(path, s.token, { name, kind: 'read' }, s.ip);

export function user(data) {
  const s = data.pool[(exec.vu.idInTest - 1) % data.pool.length];
  const scope = `companyId=${s.companyId}` + (s.branchId && s.profile.roleLevel === 'BRANCH' ? `&branchId=${s.branchId}` : '');
  const leads = read(`/leads?${scope}&page=0&size=15`, s, 'mix-leads');
  if (check(leads, { 'leads 200': r => r.status === 200 })) {
    const rows = leads.json('content') || [];
    checkLeads(s, rows);
    if (rows.length) check(read(`/leads/${pick(rows).id}`, s, 'mix-lead-detail'), { 'lead 200': r => r.status === 200 });
  }
  sleep(1 + Math.random() * 2);
  check(read(`/whatsapp/conversations?companyId=${s.companyId}&filter=ALL&page=0&size=20`, s, 'mix-conversations'), { 'chats 200': r => r.status === 200 });
  sleep(1 + Math.random() * 2);
  if (s.profile.roleLevel !== 'BRANCH') check(read(`/leads/metrics?companyId=${s.companyId}`, s, 'mix-metrics'), { 'metrics 200': r => r.status === 200 });
  check(read(`/customers?companyId=${s.companyId}&page=0&size=15`, s, 'mix-customers'), { 'customers 200': r => r.status === 200 });
  if (Math.random() < 0.1 && s.sourceId && s.branchId) {
    const r = post('/leads', { companyId: s.companyId, branchId: s.branchId, firstName: 'Perf L7', phone: '+9198' + String(10000000 + Math.floor(Math.random() * 89999999)),
      sourceId: s.sourceId }, s.token, { name: 'mix-lead-create', kind: 'write' }, s.ip);
    check(r, { 'create 2xx': x => x.status === 200 || x.status === 201 });
  }
  sleep(2 + Math.random() * 4);
}

/** AI suggest-reply on one conversation of the branch whose AI provider points at the fake AI (300-1500 ms). */
export function ai(data) {
  if (!data.aiConversation) return;
  const s = data.pool.find(p => p.email === __ENV.L7_AI_EMAIL) || data.pool[0];
  const r = post(`/ai/conversations/${data.aiConversation}/suggest-reply`, undefined, s.token, { name: 'ai-suggest' }, s.ip);
  check(r, { 'ai 200': x => x.status === 200 });
}
