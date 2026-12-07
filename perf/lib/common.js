// Phase 0.5 (guide Step 4.1): shared helpers for the k6 baseline scenarios.
// Runs inside the grafana/k6 container on the staging Docker network (perf/scripts/run-baseline.sh).
import http from 'k6/http';
import { check, sleep } from 'k6';
import { SharedArray } from 'k6/data';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';

export const BASE = __ENV.BASE || 'http://frontend:8080';
export const API = `${BASE}/api/v1`;
export const MAIL = __ENV.MAIL || 'http://mailpit:8025';
export const PASSWORD = __ENV.SEED_USER_PASSWORD;

/** Every cross-tenant / out-of-scope row seen during a run (must stay 0). */
export const isolationViolations = new Counter('isolation_violations');

/** deploy/staging/personas.csv: tenant, persona, email, company, branch, timezone. */
export const personas = new SharedArray('personas', () => {
  const NL = String.fromCharCode(10), CR = String.fromCharCode(13);
  const [head, ...lines] = open('/perf/personas.csv').split(NL).map(l => l.split(CR).join('')).filter(l => l.trim());
  const keys = head.split(',');
  return lines.map(l => { const v = l.split(','); return Object.fromEntries(keys.map((k, i) => [k, v[i] || ''])); });
});

export function byPersona(kind, tenants) {
  return personas.filter(p => p.persona === kind && (!tenants || tenants.includes(p.tenant)));
}

/**
 * A distinct, public-looking client address per virtual user. The load generator sits on a private network, like a
 * load balancer: nginx passes X-Forwarded-For on and the API takes the right-most non-proxy address (ClientIpResolver).
 * Without it every login would come from one address and hit the per-IP login limit (30 a minute).
 */
export function clientIp(seed) {
  const n = (seed * 2654435761) >>> 0;
  return `100.${64 + (n % 64)}.${(n >> 8) & 255}.${1 + ((n >> 16) % 254)}`;
}

function headers(token, ip, extra) {
  const h = Object.assign({ 'Content-Type': 'application/json', 'X-Forwarded-For': ip || clientIp(exec.vu.idInTest || 1) }, extra || {});
  if (token) h.Authorization = `Bearer ${token}`;
  return h;
}

export function get(path, token, tags, ip) {
  return http.get(`${API}${path}`, { headers: headers(token, ip), tags: tags || {} });
}

export function post(path, body, token, tags, ip) {
  return http.post(`${API}${path}`, body === undefined ? null : JSON.stringify(body), { headers: headers(token, ip), tags: tags || {} });
}

/** The newest login code Mailpit holds for an address (sent after notBefore, epoch ms). */
function codeFromMailpit(email, notBefore) {
  for (let i = 0; i < 40; i++) {
    const list = http.get(`${MAIL}/api/v1/search?query=${encodeURIComponent('to:' + email)}&limit=5`, { tags: { name: 'mailpit' } });
    if (list.status === 200) {
      for (const m of list.json('messages') || []) {
        if (Date.parse(m.Created) < notBefore - 2000) continue;
        const msg = http.get(`${MAIL}/api/v1/message/${m.ID}`, { tags: { name: 'mailpit' } });
        const code = /\b(\d{4,8})\b/.exec(msg.json('Text') || '');
        if (code) return code[1];
      }
    }
    sleep(0.25);
  }
  return null;
}

/**
 * The real login: password, then the emailed code (Mailpit). Returns {token, profile} or null.
 * Requests are tagged name=login / name=verify-otp / name=profile so they can be reported apart.
 */
export function login(email, ip) {
  const started = Date.now();
  const r = post('/auth/login', { email, password: PASSWORD }, null, { name: 'login' }, ip);
  if (!check(r, { 'login 200': x => x.status === 200 })) return null;
  let token = r.json('token');
  if (!token) {
    const code = codeFromMailpit(email, started);
    if (!code) return null;
    const v = post('/auth/verify-otp', { email, otp: code, challengeId: r.json('challengeId') }, null, { name: 'verify-otp' }, ip);
    if (!check(v, { 'verify 200': x => x.status === 200 })) return null;
    token = v.json('token');
  }
  const p = get('/auth/profile', token, { name: 'profile' }, ip);
  if (!check(p, { 'profile 200': x => x.status === 200 })) return null;
  return { token, profile: p.json(), email, ip };
}

/** Logs a pool of users in during setup() (paced under the per-user code limit of one a minute). */
export function loginPool(list, limit) {
  const out = [];
  for (let i = 0; i < list.length && out.length < limit; i++) {
    const s = login(list[i].email, clientIp(100000 + i));
    if (s) out.push(Object.assign(s, { tenant: list[i].tenant, persona: list[i].persona }));
  }
  return out;
}

/**
 * Isolation under load: every lead row must belong to the user's organization and allowed companies; branch-level
 * users only their branches; OWN users only leads assigned to them. Counts every violation.
 */
export function checkLeads(session, rows) {
  const p = session.profile;
  const companies = new Set((p.allowedCompanies || []).map(c => c.id));
  const branches = new Set((p.allowedBranches || []).map(b => b.id));
  const branchLevel = p.roleLevel === 'BRANCH';
  const own = p.dataScope === 'OWN';
  let bad = 0;
  for (const l of rows || []) {
    if (l.organizationId !== undefined && l.organizationId !== null && l.organizationId !== p.organizationId) bad++;
    else if (companies.size && !companies.has(l.companyId)) bad++;
    else if (branchLevel && branches.size && !branches.has(l.branchId)) bad++;
    else if (own && l.assignedToUserId !== p.id) bad++;
  }
  if (bad) isolationViolations.add(bad, { email: session.email });
  return bad;
}

export function pick(list) { return list[Math.floor(Math.random() * list.length)]; }

/**
 * The company a session works in: its first allowed company or branch's company; organization admins have none
 * listed (they see every company), so the organization's first company is used.
 */
export function companyOf(s) {
  const p = s.profile;
  if (p.allowedCompanies && p.allowedCompanies.length) return p.allowedCompanies[0].id;
  if (p.allowedBranches && p.allowedBranches.length) return p.allowedBranches[0].companyId;
  const r = get(`/tenant/companies?organizationId=${p.organizationId}`, s.token, { name: 'setup' }, s.ip);
  return r.status === 200 && r.json().length ? r.json()[0].id : null;
}
