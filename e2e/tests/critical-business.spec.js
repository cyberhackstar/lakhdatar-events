const { test, expect } = require('@playwright/test');

test.describe.configure({ mode: 'serial', retries: 0 });
const { required, bearer } = require('./helpers');
const mutationsEnabled = process.env.E2E_RUN_MUTATIONS === 'true';

test.describe('critical business APIs', () => {
  test.beforeEach(async ({}, testInfo) => {
    test.skip(testInfo.project.name !== 'chromium', 'stateful staging mutation suite runs once per release');
  });
  test('admin and staff authorization surfaces work', async ({ request }) => {
    const admin = await request.get('/api/v1/admin/dashboard', { headers: { Authorization: bearer('E2E_ADMIN_BEARER') } });
    expect(admin.status()).toBe(200);
    const staff = await request.get('/api/v1/staff/events', { headers: { Authorization: bearer('E2E_STAFF_BEARER') } });
    expect(staff.status()).toBe(200);
  });

  test('checkout idempotency returns the same logical order on retry', async ({ request }) => {
    test.skip(!mutationsEnabled, 'stateful checkout mutation gate disabled');
    const eventId = required('E2E_EVENT_ID');
    const ticketTypeId = required('E2E_TICKET_TYPE_ID');
    const email = required('E2E_CHECKOUT_EMAIL');
    const key = required('E2E_IDEMPOTENCY_KEY');
    const body = {
      eventId,
      customerName: 'Enterprise E2E',
      customerEmail: email,
      customerPhone: '+919999999999',
      idempotencyKey: key,
      items: [{ ticketTypeId, quantity: 1 }],
    };
    const first = await request.post('/api/v1/public/checkout', { data: body });
    expect(first.status()).toBe(200);
    const a = await first.json();
    const second = await request.post('/api/v1/public/checkout', { data: body });
    expect(second.status()).toBe(200);
    const b = await second.json();
    expect(b.orderPublicId).toBe(a.orderPublicId);
    if (process.env.E2E_ENV === 'staging' && process.env.E2E_FIXTURE_PROVIDER === 'RAZORPAY') {
      for (const checkout of [a, b]) {
        expect(checkout.provider).toBe('RAZORPAY');
        expect(checkout.amountMinorUnits).toBe(10000);
        expect(checkout.currency).toBe('INR');
        expect(Boolean(checkout.providerPublicKey?.startsWith('rzp_test_'))).toBe(true);
        expect(Boolean(checkout.providerOrderId?.startsWith('order_'))).toBe(true);
      }
      expect(Boolean(a.orderPublicId && a.providerOrderId === b.providerOrderId)).toBe(true);
      console.log('Razorpay test order created and reused on retry');
      const unsigned = await request.post('/api/v1/webhooks/razorpay', { data: {}, maxRedirects: 0 });
      expect(unsigned.status()).toBe(401);
      expect((await unsigned.json()).code).toBe('INVALID_WEBHOOK');
      console.log('Unsigned Razorpay webhook rejected');
    }
  });

  test('a real QR credential can only be accepted once', async ({ request }) => {
    test.skip(!mutationsEnabled, 'stateful check-in mutation gate disabled');
    if (process.env.E2E_ENV === 'staging') {
      const { raceAdmissions } = require('../support/gate-race');
      const summary = await raceAdmissions(required('E2E_BASE_URL'), process.env);
      console.log('GATE_RACE', JSON.stringify(summary));
      return;
    }
    const response = await request.post('/api/v1/checkin/scan', {
      headers: { Authorization: bearer('E2E_STAFF_BEARER'), 'Content-Type': 'application/json' },
      data: {
        eventId: required('E2E_EVENT_ID'),
        qrToken: required('E2E_QR_TOKEN'),
        gate: required('E2E_GATE'),
      },
    });
    expect(response.status()).toBe(200);
    const first = await response.json();
    expect(first.result).toBe('ACCEPTED');
    expect(first.ticketPosition).toBeGreaterThanOrEqual(1);
    expect(first.orderTicketCount).toBeGreaterThanOrEqual(first.ticketPosition);

    const secondResponse = await request.post('/api/v1/checkin/scan', {
      headers: { Authorization: bearer('E2E_STAFF_BEARER'), 'Content-Type': 'application/json' },
      data: {
        eventId: required('E2E_EVENT_ID'),
        qrToken: required('E2E_QR_TOKEN'),
        gate: required('E2E_GATE'),
      },
    });
    expect(secondResponse.status()).toBe(200);
    const second = await secondResponse.json();
    expect(second.result).toBe('ALREADY_USED');
  });
});
