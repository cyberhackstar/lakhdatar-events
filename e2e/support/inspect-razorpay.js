'use strict';
const assert = require('node:assert/strict');
const {adminCredentials, assertSafeTarget, makeClient, login} = require('./provision');

async function inspect(run, read, onMatch = () => {}) {
  assert.match(run, /^[1-9]\d{0,18}-[1-9]\d{0,5}$/);
  const slug = 'rzptest-' + run;
  const events = await read('admin/events/cursor?q=' + slug);
  const matches = events.items.filter(e => e.slug === slug && e.name === 'Enterprise E2E ' + run);
  assert.equal(matches.length, 1);
  const event = matches[0];
  const query = '?page=0&size=100&q=' + encodeURIComponent(event.name);
  const refunds = (await read('finance/refunds' + query)).items.filter(r => r.eventName === event.name);
  assert.equal(refunds.length, 1);
  const r = refunds[0];
  assert.ok(r.amountMinor === 10000 && r.currency === 'INR' && r.paymentId && r.refundId && r.orderNumber);
  const entries = (await read('finance/ledger' + query)).items.filter(e => e.eventName === event.name);
  const balanced = entries.length === 2 && entries.every(e => e.paymentId === r.paymentId
    && e.orderNumber === r.orderNumber && e.currency === 'INR')
    && entries.some(e => e.entryType === 'SALE' && e.amountMinor === 10000)
    && entries.some(e => e.entryType === 'REFUND' && e.amountMinor === -10000 && e.refundId === r.refundId);
  const allowed = ['REQUESTED','PROCESSING','COMPLETED','PENDING','PROCESSED','FAILED','CREATED',
    'RZP_ACCESS_DENIED','RZP_ALREADY_REFUNDED','RZP_DISABLED','RZP_DISPUTED',
    'RZP_DUPLICATE_RECEIPT','RZP_INVALID_AMOUNT','RZP_INVALID_INPUT','RZP_INVALID_KEY',
    'RZP_KEY_CONFLICT','RZP_LOW_BALANCE','RZP_NOT_CAPTURED','RZP_REJECTED',
    'RZP_UNSUPPORTED'];
  const status = value => allowed.includes(value?.toUpperCase()) ? value.toUpperCase() : 'UNKNOWN';
  console.log('RZ_REFUND ' + JSON.stringify({status:status(r.status),provider:status(r.providerStatus),balanced}));
  const orders = await read('admin/events/' + event.id + '/orders?page=0&size=50&q=' + encodeURIComponent(r.orderNumber));
  const selected = (orders.items || orders.rows).filter(o => o.orderNumber === r.orderNumber);
  assert.ok(selected.length === 1 && selected[0].orderId);
  const receipt = await read('admin/qualification/razorpay/' + selected[0].orderId);
  if (entries.some(e => e.entryType === 'SALE' && e.amountMinor === r.amountMinor &&
      e.paymentId === r.paymentId && e.orderNumber === r.orderNumber && e.currency === r.currency)) onMatch();
  const captured = receipt.captured === true;
  const refunded = receipt.refunded === true;
  console.log('RZ_EVIDENCE ' + JSON.stringify({balanced,captured,refunded}));
  assert.ok(r.status === 'COMPLETED' && balanced && captured && refunded);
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
  });
}

if (require.main === module) main(process.env).catch(() => {
  console.error('Razorpay inspection failed or incomplete. Sensitive details suppressed.');
  process.exitCode = 1;
});
module.exports = {inspect};
