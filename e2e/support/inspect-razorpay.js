'use strict';
const assert = require('node:assert/strict');
const {adminCredentials, assertSafeTarget, makeClient, login} = require('./provision');

const allowed = new Set(['REQUESTED','PROCESSING','COMPLETED','PENDING','PROCESSED','FAILED','CREATED',
    'RZP_ACCESS_DENIED','RZP_ALREADY_REFUNDED','RZP_DISABLED','RZP_DISPUTED',
    'RZP_DUPLICATE_RECEIPT','RZP_INVALID_AMOUNT','RZP_INVALID_INPUT','RZP_INVALID_KEY',
    'RZP_KEY_CONFLICT','RZP_LOW_BALANCE','RZP_NOT_CAPTURED','RZP_REJECTED',
    'RZP_INVALID_PAYMENT','RZP_INVALID_RECEIPT','RZP_INVALID_SPEED','RZP_INVALID_NOTES',
    'RZP_EXTRA_FIELD','RZP_UNSUPPORTED']);
function status(value) {
  const code = typeof value === 'string' ? value.toUpperCase() : '';
  return allowed.has(code) ? code : 'UNKNOWN';
}

// Return counts only. Several failed local requests need not represent several transfers.
function history(rows, entries) {
  const counts = field => {
    const totals = {};
    for (const row of rows) {
      const key = status(row[field]);
      totals[key] = (totals[key] || 0) + 1;
    }
    return totals;
  };
  return {
    requests:rows.length, statuses:counts('status'), provider:counts('providerStatus'),
    sales:entries.filter(e => e.entryType === 'SALE').length,
    credits:entries.filter(e => e.entryType === 'REFUND').length,
  };
}

// A failed sandbox sale stays failed even if its investigation is conclusive.
async function reviewRejected(run, refunds, entries, read) {
  const sale = entries[0];
  if (entries.length !== 1 || sale.entryType !== 'SALE' || sale.amountMinor !== 10000 ||
      sale.currency !== 'INR' || !sale.paymentId || !sale.orderNumber || refunds.length < 2 ||
      refunds.length > 100 || !refunds.every(r => r.status === 'FAILED' && r.amountMinor === 10000 &&
        r.currency === 'INR' && r.paymentId === sale.paymentId && r.orderNumber === sale.orderNumber &&
        r.refundId) || new Set(refunds.map(r => r.refundId)).size !== refunds.length) return;
  const result = await read('admin/qualification/razorpay/rejected/' + run);
  assert.ok(result.failedRequests === refunds.length);
  const output = {};
  for (const key of ['failedRequests','held','linked','refundEvents','providerRows','refundedMinor']) {
    assert.ok(Number.isSafeInteger(result[key]) && result[key] >= 0 && result[key] <= 10000);
    output[key] = result[key];
  }
  for (const key of ['signedCapture','signedRefund','providerCaptured']) {
    assert.ok(typeof result[key] === 'boolean');
    output[key] = result[key];
  }
  console.log('RZ_REJECTED_REVIEW ' + JSON.stringify(output));
}

async function snapshot(run, read) {
  assert.match(run, /^[1-9]\d{0,18}-[1-9]\d{0,5}$/);
  const slug = 'rzptest-' + run;
  const events = await read('admin/events/cursor?q=' + slug);
  const matches = events.items.filter(e => e.slug === slug && e.name === 'Enterprise E2E ' + run);
  assert.equal(matches.length, 1);
  const event = matches[0];
  const query = '?page=0&size=100&q=' + encodeURIComponent(event.name);
  const refundPage = await read('finance/refunds' + query);
  const ledgerPage = await read('finance/ledger' + query);
  const refunds = refundPage.items.filter(r => r.eventName === event.name);
  const entries = ledgerPage.items.filter(e => e.eventName === event.name);
  const truncated = [refundPage,ledgerPage].some(page =>
    page.page !== 0 || page.totalPages > 1 || page.total !== page.items.length);
  console.log('RZ_HISTORY ' + JSON.stringify({...history(refunds, entries),truncated}));
  assert.ok(!truncated);
  return {event, refunds, entries};
}

async function inspect(run, read, onMatch = () => {}, historical = false) {
  const {event, refunds, entries} = await snapshot(run, read);
  let r = refunds[0];
  if (historical && refunds.length > 1) {
    await reviewRejected(run, refunds, entries, read);
    // Only a historical inspection may contain failed attempts preceding a single settlement.
    // New checkout qualification below remains strict about exactly one request.
    const completed = refunds.filter(x => x.status === 'COMPLETED');
    assert.equal(completed.length, 1);
    r = completed[0];
    assert.ok(refunds.every(x => x.refundId && x.paymentId === r.paymentId &&
      x.amountMinor === r.amountMinor && x.currency === r.currency && x.orderNumber === r.orderNumber &&
      (x === r || x.status === 'FAILED')));
    assert.equal(new Set(refunds.map(x => x.refundId)).size, refunds.length);
  } else {
    assert.equal(refunds.length, 1);
  }
  assert.ok(r.amountMinor === 10000 && r.currency === 'INR' && r.paymentId && r.refundId && r.orderNumber);
  const balanced = entries.length === 2 && entries.every(e => e.paymentId === r.paymentId
    && e.orderNumber === r.orderNumber && e.currency === 'INR')
    && entries.some(e => e.entryType === 'SALE' && e.amountMinor === 10000)
    && entries.some(e => e.entryType === 'REFUND' && e.amountMinor === -10000 && e.refundId === r.refundId);
  console.log('RZ_REFUND ' + JSON.stringify({status:status(r.status),provider:status(r.providerStatus),balanced}));
  const orders = await read('admin/events/' + event.id + '/orders?page=0&size=50&q=' + encodeURIComponent(r.orderNumber));
  const selected = (orders.items || orders.rows).filter(o => o.orderNumber === r.orderNumber);
  assert.ok(selected.length === 1 && selected[0].orderId);
  const endpoint = historical ? 'history/' + run + '/' : '';
  const receipt = await read('admin/qualification/razorpay/' + endpoint + selected[0].orderId);
  if (entries.some(e => e.entryType === 'SALE' && e.amountMinor === r.amountMinor &&
      e.paymentId === r.paymentId && e.orderNumber === r.orderNumber && e.currency === r.currency)) onMatch();
  const captured = receipt.captured === true;
  const refunded = receipt.refunded === true;
  console.log('RZ_EVIDENCE ' + JSON.stringify({balanced,captured,refunded}));
  assert.ok(r.status === 'COMPLETED' && balanced && captured && refunded);
  return {paymentId:r.paymentId, requests:refunds.length};
}

async function main(env) {
  assert.equal(env.E2E_ENV, 'staging');
  const creds = adminCredentials(env);
  assertSafeTarget(env.E2E_BASE_URL, env, creds.file);
  const client = makeClient(env.E2E_BASE_URL, () => {});
  const {token} = await login(client, creds.email, creds.password, {totpSecret:creds.totpSecret, label:'Admin'});
  await inspect(env.INSPECT_RUN, async path => {
    console.log('RZ_READ ' + (path.startsWith('admin/qualification/') ? 'receipts' : path.split('?')[0].split('/').at(-1)));
    return (await client.api('GET','/api/v1/' + path,{token})).json;
  }, () => {
    if (env.GITHUB_OUTPUT) require('node:fs').appendFileSync(env.GITHUB_OUTPUT, 'matched=true\n');
  }, true);
}

if (require.main === module) main(process.env).catch(() => {
  console.error('Razorpay inspection failed or incomplete. Sensitive details suppressed.');
  process.exitCode = 1;
});
module.exports = {inspect, history};
