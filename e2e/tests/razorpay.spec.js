'use strict';

const { test, expect } = require('@playwright/test');
const { mailSlurpRequest } = require('../support/test-inbox');
const { inspect } = require('../support/inspect-razorpay');
const { validateServerPaymentSafety } = require('../support/provision');
const { required, bearer } = require('./helpers');

const origin = 'https://staging-events.neelastack.com';
const trusted = new Set(['https://api.razorpay.com', 'https://checkout.razorpay.com']);
const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;
function check(ok) { if (!ok) throw new Error('Qualification condition failed'); }

// Only interact with the provider's simulator after checking the server mode,
// the exact new order, and the test public key. Never type bank credentials.
async function simulate(context, step, email) {
  const done = new Set();
  const controls = [
    ['guest', /^(?:skip|skip for now|continue as guest|pay as guest|skip login)$/i],
    ['contact', /^continue$/i],
    ['netbanking', /^net\s*banking$/i],
    ['bank', /^(?:HDFC|ICICI|SBI|[a-z][a-z .&()-]{1,60} bank(?: of [a-z ]+| ltd\.?)?)(?:\s*\([a-z]+\))?$/i],
    ['continue', /^(?:pay(?: now)?(?:\s*₹\s*100(?:\.00)?)?|continue|proceed)$/i],
    ['success', /^(?:success|simulate success)$/i],
  ];
  const deadline = Date.now() + 60_000;
  const blocked = new Set();
  while (Date.now() < deadline) {
    for (const page of context.pages()) {
      for (const frame of page.frames()) {
        if (!trusted.has(new URL(frame.url(), origin).origin)) continue;
        for (const [label, pattern] of controls) {
          if (done.has(label)) continue;
          if (label === 'contact' && (done.has('bank') || done.has('netbanking'))) continue;
          if (label === 'bank' && !done.has('netbanking')) continue;
          if (label === 'continue' && !done.has('bank')) continue;
          if (label === 'success' && (!done.has('bank') || !/mock|bank|payment/i.test(new URL(frame.url()).pathname))) continue;
          let visible = frame.getByText(pattern).or(frame.getByRole('button', {name:pattern})).filter({visible:true});
          if (label === 'bank') {
            // Methods and banks both use radios. Only select a labelled bank row,
            // never a payment-method radio or an unavailable bank.
            const bankRows = frame.locator('label').filter({has:frame.locator('input[type=radio]:enabled')})
              .filter({hasText:/\bbank\b/i,hasNotText:/unavailable|disabled|down|other banks|net *banking|select bank/i})
              .filter({visible:true});
            if (await bankRows.count()) visible = bankRows;
          }
          // The simulator often lists multiple supported banks together.
          const count = await visible.count();
          if (!count) continue;
          // During hydration the hosted modal can replace the options or briefly
          // cover them. Probe actionability without submitting a bank request.
          let target;
          for (let i = 0; i < Math.min(count, 5); i++) {
            const candidate = visible.nth(i);
            try {
              await candidate.click({trial:true,timeout:700});
              target = candidate;
              break;
            } catch (err) {
              if (!blocked.has(label)) {
                blocked.add(label);
                const reason = /intercepts pointer/.test(err.message) ? 'covered'
                  : /not enabled/.test(err.message) ? 'disabled' : 'not-ready';
                console.log('RZ_CONTROL',label,reason);
              }
            }
          }
          if (!target) continue;
          if (label === 'contact') {
            const phone = frame.locator('input[type=tel], input[autocomplete=tel], input[name=contact]').filter({visible:true});
            if (await phone.count() === 1 && !(await phone.inputValue()) && await phone.isEditable()) {
              const hint = await phone.getAttribute('placeholder') || '';
              if (/mobile|phone|contact/i.test(hint)) await phone.fill('9000090000');
            }
            const address = frame.locator('input[type=email]').filter({visible:true});
            if (await address.count() === 1 && !(await address.inputValue()) && await address.isEditable()) {
              await address.fill(email);
            }
          }
          step(label);
          await target.click({timeout: 6000});
          done.add(label);
          if (label === 'success') return;
          break;
        }
      }
    }
    await new Promise(resolve => setTimeout(resolve, 500));
  }
  // Log only known UI states, never page contents, URLs, customer or payment references.
  for (const page of context.pages()) for (const frame of page.frames()) {
    if (!trusted.has(new URL(frame.url(), origin).origin)) continue;
    const flags = await frame.evaluate(() => {
      const text = document.body?.innerText || '';
      return {
        testMode: /test mode/i.test(text), netbanking: /net *banking/i.test(text),
        contact: /contact|mobile number/i.test(text), bank: /hdfc|icici|state bank/i.test(text),
        pay: /pay now|continue|proceed/i.test(text), success: /success/i.test(text),
        error: /error|unavailable|failed/i.test(text),
        guest: /skip|guest/i.test(text), login: /login|sign in/i.test(text),
        otp: /enter otp|enter the otp|verification code/i.test(text),
        captcha: /captcha|verify you are human/i.test(text),
        fields: [...document.querySelectorAll('input:not([type=radio])')].filter(b => b.getClientRects().length)
          .map(b => [b.type, b.value.length, b.validity.valid, b.required, b.checked]),
        hints: [...new Set((text.toLowerCase().match(/\b(incorrect|missing|required|please|valid|invalid|enter|name|email|country|number|phone|mobile|confirm|agree|india|international|address|order|details|contact|test|testmode|success|failure|failed|retry|cancel|back|select|security|code|bank|netbanking|payment|not|available|continue|proceed|now|something|went|wrong|use|other|methods|otp|sandbox|mode|cannot|pay|upi|cards|qr|mobile|unsupported|complete|declined|restricted)\b/g) || []))],
        buttons: [...document.querySelectorAll('button,[role=button]')].filter(b => b.getClientRects().length)
          .map(b => (b.innerText || '').trim().match(/^(?:skip|continue|pay|proceed|net *banking|allow|confirm|close|dismiss|not now|next|okay|got it|accept|success|verify|login|view all|show all|more|select|bank|retry|search)/i)?.[0] || '-').slice(0,30),
      };
    }).catch(() => null);
    console.log('RZ_UI ' + JSON.stringify(flags));
  }
  throw new Error('Hosted simulator not available');
}

if (process.env.E2E_RAZORPAY_FLOW === 'true') {
  test.use({ trace: 'off', screenshot: 'off', video: 'off' });
  test.describe.configure({retries:0});
  test('Razorpay sandbox capture, ticket, email, refund and signed receipts', async ({page, request}) => {
    test.setTimeout(540_000);
    page.setDefaultTimeout(20_000);
    let current;
    const step = name => { current = name; console.log('RZ_STAGE ' + name); };
    let inboxId;
    const key = required('E2E_MAILSLURP_API_KEY');
    try {
      step('preflight');
      const slug = required('E2E_EVENT_SLUG');
      const eventId = required('E2E_EVENT_ID');
      check(process.env.E2E_ENV === 'staging' && process.env.E2E_BASE_URL === origin
        && process.env.E2E_RUN_MUTATIONS === 'true' && process.env.E2E_FIXTURE_PROVIDER === 'RAZORPAY'
        && /^rzptest-\d+-\d+$/.test(slug) && uuid.test(eventId));
      const options = {headers:{Authorization:bearer('E2E_ADMIN_BEARER')}, maxRedirects:0, maxRetries:0};
      async function read(path) {
        const response = await request.get(origin + '/api/v1/' + path, options);
        check(response.status() === 200);
        return response.json();
      }
      async function safe() {
        validateServerPaymentSafety(await read('admin/qualification/payment-safety'), 'RAZORPAY', 'staging');
      }
      await safe();
      const inbox = await mailSlurpRequest(key,'POST','/inboxes?expiresIn=3600000');
      inboxId = inbox.id || inbox.inboxId;
      check(uuid.test(inboxId) && inbox.emailAddress);
      step('select_ticket');
      await page.goto(origin + '/events/' + slug, {waitUntil:'domcontentloaded'});
      const group = page.getByRole('group',{name:/Quantity for E2E General/i});
      await group.getByRole('button',{name:'Increase'}).click();
      await expect(group.locator('output')).toHaveText('1');
      await page.getByRole('button',{name:/Continue to checkout/i}).first().click();
      await page.waitForURL(url => url.origin === origin && url.pathname === '/checkout');
      await page.locator('#customerName').fill('Staging Qualification');
      await page.locator('#customerEmail').fill(inbox.emailAddress);
      await page.locator('#customerPhone').fill('9000090000');
      await page.locator('input[formcontrolname="accepted"]').check();
      step('checkout');
      const result = page.waitForResponse(r => r.url() === origin + '/api/v1/public/checkout/verify'
        && r.request().method() === 'POST', {timeout:130000}).then(r => r.json()).catch(() => null);
      const [response] = await Promise.all([
        page.waitForResponse(r => r.url() === origin + '/api/v1/public/checkout' && r.request().method() === 'POST'),
        page.getByRole('button',{name:/Pay securely/i}).click(),
      ]);
      const order = await response.json();
      check(response.ok() && order.provider === 'RAZORPAY' && order.providerPublicKey?.startsWith('rzp_test_')
        && order.providerOrderId?.startsWith('order_') && order.amountMinorUnits === 10000 && order.currency === 'INR'
        && uuid.test(order.orderPublicId) && order.orderNumber);
      const receipts = () => read('admin/qualification/razorpay/' + order.orderPublicId);
      const before = await receipts();
      check(before.captured === false && before.refunded === false);
      step('hosted_test_bank');
      await simulate(page.context(),step,inbox.emailAddress);
      step('confirmation');
      const paid = await result;
      check(paid?.orderPublicId === order.orderPublicId && paid.orderNumber === order.orderNumber
        && ['CONFIRMED','COMPLETED'].includes(paid.status) && paid.tickets?.length === 1
        && paid.transactionId?.startsWith('pay_'));
      const q = encodeURIComponent(order.orderNumber);
      const ledger = async () => (await read('finance/ledger?q=' + q + '&page=0&size=100')).items
        .filter(row => row.orderNumber === order.orderNumber);
      step('check_sale');
      const rows = await ledger();
      const sale = rows[0];
      check(rows.length === 1 && sale.entryType === 'SALE' && sale.amountMinor === 10000
        && sale.currency === 'INR' && uuid.test(sale.paymentId));
      const orders = await read('admin/events/' + eventId + '/orders?q=' + q + '&page=0&size=50');
      const matches = (orders.items || orders.rows).filter(row => row.orderId === order.orderPublicId);
      check(matches.length === 1 && matches[0].ticketCount === 1 && matches[0].orderNumber === order.orderNumber
        && matches[0].customerEmail.toLowerCase() === inbox.emailAddress.toLowerCase());
      step('email');
      let delivered = false;
      try {
        const mail = await mailSlurpRequest(key,'GET','/waitForLatestEmail?inboxId=' + inboxId + '&timeout=120000&unreadOnly=true',undefined,140000);
        const body = [mail.body,mail.textBody,mail.htmlBody].join(' ');
        delivered = body.includes(order.orderNumber) && body.includes(paid.transactionId);
      } catch { /* still refund the verified sandbox order */ }
      console.log('RZ_EMAIL_VERIFIED ' + delivered);
      step('single_refund');
      await safe();
      const refund = await request.post(origin + '/api/v1/admin/payments/' + sale.paymentId + '/refund',
        {...options,params:{reason:'Disposable Razorpay staging qualification'}});
      check(refund.status() === 200);
      const payload = await refund.json();
      check(payload.paymentId === sale.paymentId && payload.amountMinor === 10000);
      // A terminal response cannot be fixed by a three-minute browser wait.
      // Read the saved finance category and receipts without a second POST.
      if (payload.status === 'FAILED') {
        step('refund_rejected');
        await inspect(slug.slice('rzptest-'.length), read);
      }
      step('reconcile');
      let previous;
      await expect.poll(async () => {
        const entries = await ledger();
        const receipt = await receipts();
        const balanced = entries.length === 2 && entries.every(r => r.paymentId === sale.paymentId && r.currency === 'INR')
          && entries.some(r => r.entryType === 'SALE' && r.amountMinor === 10000)
          && entries.some(r => r.entryType === 'REFUND' && r.amountMinor === -10000 && r.refundId);
        const state = JSON.stringify({balanced,captured:receipt.captured === true,refunded:receipt.refunded === true});
        if (previous !== state) console.log('RZ_EVIDENCE ' + state);
        previous = state;
        return balanced && receipt.captured === true && receipt.refunded === true;
      }, {timeout:180000,intervals:[5000]}).toBe(true);
      step('verify_refund_history');
      await inspect(slug.slice('rzptest-'.length), read);
      step('verify_delivery');
      check(delivered);
    } catch {
      throw new Error('Razorpay qualification failed during ' + current + '. Sensitive details suppressed.');
    } finally {
      if (uuid.test(inboxId)) await mailSlurpRequest(key,'DELETE','/inboxes/' + inboxId);
    }
  });
}
