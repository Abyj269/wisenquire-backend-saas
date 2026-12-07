// L6 (plan §6 Phase 0.5): one broadcast to 10,000 recipients on a t01 number. The fake Meta answers every send after
// 300-1500 ms (docker-compose.perf.yml). This script creates and starts it, then follows its progress; run-baseline.sh
// runs L2 at the same time for the noisy-neighbour check.
import { check, sleep } from 'k6';
import { byPersona, loginPool, get, post, companyOf } from '../lib/common.js';

const RECIPIENTS = Number(__ENV.L6_RECIPIENTS || 10000);

export const options = {
  setupTimeout: '5m',
  scenarios: { broadcast: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: __ENV.L6_MAX || '30m' } },
};

export function setup() {
  const [admin] = loginPool(byPersona('ORG_ADMIN', ['t01']), 1);
  admin.companyId = companyOf(admin);
  admin.branchId = Number(__ENV.L6_BRANCH_ID || 0) || null;
  return { admin };
}

export default function (data) {
  const a = data.admin;
  const numbers = [];
  for (let i = 0; i < RECIPIENTS; i++) numbers.push('+9715' + String(10000000 + i));
  const created = post('/broadcasts', { companyId: a.companyId, branchId: a.branchId, whatsappConfigurationId: Number(__ENV.L6_CONFIG_ID),
    name: 'Perf L6 ' + (__ENV.RUN_ID || ''), templateName: 'hello_world', templateLanguage: 'en_US', audienceType: 'CUSTOM_NUMBERS', customNumbers: numbers },
    a.token, { name: 'broadcast-create' }, a.ip);
  if (!check(created, { 'broadcast created': r => r.status === 200 || r.status === 201 })) { console.error('create: ' + created.status + ' ' + created.body); return; }
  const id = created.json('id');
  const started = Date.now();
  const send = post(`/broadcasts/${id}/send`, undefined, a.token, { name: 'broadcast-send' }, a.ip);
  if (!check(send, { 'broadcast started': r => r.status === 200 })) { console.error('send: ' + send.status + ' ' + send.body); return; }
  let last = {};
  for (;;) {
    sleep(10);
    const r = get(`/broadcasts/${id}`, a.token, { name: 'broadcast-status' }, a.ip);
    if (r.status !== 200) continue;
    last = r.json();
    console.log(`broadcast ${id}: status=${last.status} sent=${last.sentCount} failed=${last.failedCount} after ${Math.round((Date.now() - started) / 1000)} s`);
    if (['COMPLETED', 'FAILED', 'CANCELLED', 'PARTIALLY_SENT'].includes(last.status)) break;
  }
  console.log(`RESULT broadcast ${id} status=${last.status} sent=${last.sentCount} failed=${last.failedCount} seconds=${Math.round((Date.now() - started) / 1000)}`);
}
