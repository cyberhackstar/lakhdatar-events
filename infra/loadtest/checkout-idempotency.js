import http from 'k6/http';
import { check } from 'k6';
import { Rate } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || '').replace(/\/$/, '');
const EVENT_ID = __ENV.EVENT_ID || '';
const TICKET_TYPE_ID = __ENV.TICKET_TYPE_ID || '';
if (!BASE_URL || !EVENT_ID || !TICKET_TYPE_ID) throw new Error('Set BASE_URL, EVENT_ID and TICKET_TYPE_ID.');
// Parse the host from an absolute HTTP(S) URL without relying on Node/browser URL globals.
// k6 runs these scripts from stdin in a small JS runtime, so the browser/Node URL constructor is not portable here.
const BASE_URL_HOST_MATCH = /^https?:\/\/(\[[0-9a-f:.]+\]|[^/:?#@]+)(?::\d+)?(?:[/?#]|$)/i.exec(BASE_URL);
if (!BASE_URL_HOST_MATCH) throw new Error('BASE_URL must be an absolute HTTP(S) URL without embedded credentials.');
const BASE_URL_HOST = BASE_URL_HOST_MATCH[1].replace(/^\[|\]$/g, '').toLowerCase();
const IS_PRODUCTION_EVENTS_HOST = BASE_URL_HOST === 'events.neelastack.com' || BASE_URL_HOST.endsWith('.events.neelastack.com');
if (IS_PRODUCTION_EVENTS_HOST && __ENV.ALLOW_PRODUCTION_CHECKOUT_LOAD !== 'true') throw new Error('Idempotency load test is blocked against production.');

const contract = new Rate('idempotency_contract');
const successfulCreate = new Rate('idempotency_success');
const serverErrors = new Rate('idempotency_server_errors');

// Log only an HTTP status and a whitelisted machine-readable API code. Never print response
// bodies, payment-session tokens, customer details, or provider credentials into CI logs.
function safeErrorCode(response) {
  try {
    const payload = response.json();
    const candidate = payload && (payload.code || payload.errorCode || payload.error_code);
    return typeof candidate === 'string' && /^[A-Za-z0-9_.-]{1,80}$/.test(candidate)
      ? candidate : 'unavailable';
  } catch (_) {
    return 'unavailable';
  }
}

export const options = {
  // Four concurrent retries are enough to exercise idempotency races while staying within the
  // backend's minimum per-email checkout limiter (5 requests/window). Never turn this into a
  // long high-rate loop: that tests rate limiting, not idempotency.
  scenarios: { duplicate_requests: { executor: 'per-vu-iterations', vus: 4, iterations: 1, maxDuration: '30s' } },
  thresholds: {
    iterations: ['count==4'],
    idempotency_contract: ['rate>0.99'],
    idempotency_success: ['rate>0.01'],
    idempotency_server_errors: ['rate<0.01'],
    checks: ['rate>0.99'],
    http_req_duration: ['p(95)<2000','p(99)<4000']
  }
};

function checkout(TEST_KEY) {
  // Idempotency means the same key AND the same checkout payload on every retry. Changing
  // customer fields with a reused key correctly triggers IDEMPOTENCY_CONFLICT (409).
  const body = JSON.stringify({ eventId: EVENT_ID, customerName: 'Idempotency Load Test', customerEmail: 'idempotency-load@example.com', customerPhone: '9876543210', idempotencyKey: TEST_KEY, items: [{ ticketTypeId: TICKET_TYPE_ID, quantity: 1 }] });
  return http.post(`${BASE_URL}/api/v1/public/checkout`, body, { headers: { 'Content-Type': 'application/json' }, tags: { endpoint: 'checkout-idempotency' } });
}

function identity(response) {
  if (![200, 201].includes(response.status)) return null;
  try {
    const { orderPublicId, providerOrderId } = response.json();
    if ([orderPublicId, providerOrderId].every(v => typeof v === 'string' && v.trim())) {
      return { orderPublicId, providerOrderId };
    }
  } catch (_) { /* invalid response */ }
  return null;
}

// Seed once so all four retries share an identity across isolated k6 runtimes.
// Keep checkout session cookies and tokens out of the shared setup data.
export function setup() {
  const key = __ENV.TEST_IDEMPOTENCY_KEY || `LT-IDEMP-${Date.now()}`;
  const initial = checkout(key);
  const order = identity(initial);
  if (!order) throw new Error(`Checkout seed failed HTTP status=${initial.status} apiCode=${safeErrorCode(initial)}`);
  return { key, ...order };
}

export default function (seed) {
  const r = checkout(seed.key);
  const order = identity(r);
  const deterministic = order !== null && order.orderPublicId === seed.orderPublicId
    && order.providerOrderId === seed.providerOrderId;
  if (!deterministic || r.status >= 500) {
    console.error(`[checkout-idempotency] unexpected HTTP status=${r.status} apiCode=${safeErrorCode(r)}`);
  }
  contract.add(deterministic);
  successfulCreate.add(deterministic);
  serverErrors.add(r.status >= 500);
  check(r, { 'same key has deterministic outcome': x => deterministic, 'same key never returns 5xx': x => x.status < 500 });
}
