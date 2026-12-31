import http from 'k6/http';
import { check, fail } from 'k6';
import exec from 'k6/execution';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || '').replace(/\/$/, '');
const EVENT_ID = __ENV.EVENT_ID || '';
const GATE = __ENV.GATE || 'Gate 1';
const STAFF_BEARER = __ENV.STAFF_BEARER || '';
const TOKENS = (__ENV.CHECKIN_QR_TOKENS || '').split(',').map(x => x.trim()).filter(Boolean);
const RATE = Number(__ENV.CHECKIN_RATE || 2);
const DURATION = __ENV.CHECKIN_DURATION || '2m';

if (!BASE_URL || !EVENT_ID || !STAFF_BEARER || TOKENS.length === 0) fail('BASE_URL, EVENT_ID, STAFF_BEARER and CHECKIN_QR_TOKENS are required.');
if (new Set(TOKENS).size !== TOKENS.length) throw new Error('Each scanner fixture must be unique.');
if (!Number.isInteger(RATE) || RATE <= 0) fail('CHECKIN_RATE must be a positive number.');

// No ticket IDs or credentials in metric names. A missing first admission must fail too.
const admissions = TOKENS.map((_, i) => new Counter(`checkin_admitted_${i}`));
const admissionThresholds = {};
TOKENS.forEach((_, i) => { admissionThresholds[`checkin_admitted_${i}`] = ['count==1']; });

const contract = new Rate('checkin_contract');
const serverErrors = new Rate('checkin_server_errors');
const firstUse = new Trend('checkin_first_use', true);
const replay = new Trend('checkin_repeat', true);
const overBudget = new Counter('checkin_at_least_500ms');
let diagnosticFailures = 0;

function safeErrorCode(response) {
  try {
    const payload = response.json();
    const candidate = payload && (payload.code || payload.errorCode || payload.error_code);
    return typeof candidate === 'string' && /^[A-Za-z0-9_.-]{1,80}$/.test(candidate) ? candidate : 'unavailable';
  } catch (_) { return 'unavailable'; }
}

export const options = {
  scenarios: {
    scanner: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: Math.max(10, Math.ceil(RATE * 2)),
      maxVUs: Math.max(50, Math.ceil(RATE * 6))
    }
  },
  thresholds: {
    ...admissionThresholds,
    dropped_iterations: ['count==0'],
    http_req_failed: ['rate<0.01'],
    checkin_contract: ['rate>0.98'],
    checkin_server_errors: ['rate<0.01'],
    http_req_duration: ['p(95)<500', 'p(99)<1000']
  }
};

export default function () {
  const index = exec.scenario.iterationInTest % TOKENS.length;
  const token = TOKENS[index];
  const res = http.post(`${BASE_URL}/api/v1/checkin/scan`, JSON.stringify({ eventId: EVENT_ID, gate: GATE, qrToken: token }), {
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${STAFF_BEARER}`,
      'X-Correlation-ID': `scan-${EVENT_ID}-${exec.scenario.iterationInTest}` },
    redirects: 0, timeout: '12s',
    tags: { endpoint: 'checkin' }
  });
  let result;
  if (res.status === 200) {
    try { result = res.json().result; } catch (_) { /* malformed responses fail the contract */ }
  }
  admissions[index].add(result === 'ACCEPTED' ? 1 : 0);
  const expected = result === 'ACCEPTED' || result === 'ALREADY_USED';
  if (expected) (result === 'ACCEPTED' ? firstUse : replay).add(res.timings.duration);
  overBudget.add(res.timings.duration >= 500 ? 1 : 0);
  contract.add(expected);
  serverErrors.add(res.status >= 500);
  if (!expected && diagnosticFailures < 3) {
    diagnosticFailures += 1;
    console.error(`[checkin] unexpected scan response HTTP status=${res.status} apiCode=${safeErrorCode(res)}; response body and credentials omitted`);
  }
  check(res, { 'check-in endpoint returns business result': r => expected });
}
