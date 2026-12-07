// L5 (plan §6 Phase 0.5): inbound WhatsApp webhook burst: 200 messages a second for 60 s over 10 numbers, each signed
// like Meta does (X-Hub-Signature-256 = HMAC-SHA256 of the raw body with the number's app secret; the staging seed uses
// "staging-app-secret-<phone_number_id>"). Measures the acknowledgement time Meta sees (threshold p99 <= 1 s).
// About 20% of the senders are new contacts (a new lead / conversation), the rest existing chats.
import http from 'k6/http';
import crypto from 'k6/crypto';
import { check } from 'k6';
import exec from 'k6/execution';
import { BASE } from '../lib/common.js';

const NUMBERS = (__ENV.L5_NUMBERS || '').split(',').filter(Boolean);

export const options = {
  scenarios: {
    burst: { executor: 'constant-arrival-rate', rate: Number(__ENV.L5_RATE || 200), timeUnit: '1s', duration: __ENV.L5_DURATION || '60s',
      preAllocatedVUs: 100, maxVUs: 400 },
  },
  thresholds: {
    'http_req_duration{name:webhook}': ['p(99)<1000'],
    http_req_failed: ['rate<0.005'],
  },
};

export default function () {
  const i = exec.scenario.iterationInTest;
  const pnid = NUMBERS[i % NUMBERS.length];
  const newContact = i % 5 === 0;
  const from = newContact ? '9665' + String(10000000 + (i % 89999999)) : '9665' + String(10000000 + (i % 400));
  const now = Math.floor(Date.now() / 1000);
  const body = JSON.stringify({
    object: 'whatsapp_business_account',
    entry: [{ id: 'perf-waba', changes: [{ field: 'messages', value: {
      messaging_product: 'whatsapp',
      metadata: { display_phone_number: '97140000000', phone_number_id: pnid },
      contacts: [{ wa_id: from, profile: { name: 'Perf Sender' } }],
      messages: [{ from, id: `wamid.PERF.${__ENV.RUN_ID || 'x'}.${i}`, timestamp: String(now), type: 'text', text: { body: 'Perf message ' + i } }],
    } }] }],
  });
  const sig = 'sha256=' + crypto.hmac('sha256', 'staging-app-secret-' + pnid, body, 'hex');
  const r = http.post(`${BASE}/api/v1/whatsapp/webhook`, body,
    { headers: { 'Content-Type': 'application/json', 'X-Hub-Signature-256': sig }, tags: { name: 'webhook' } });
  check(r, { 'ack 200': x => x.status === 200 });
}
