'use strict';
// One reviewed disposable sale only. No raw provider API, arbitrary payment input or database writes.
const assert = require('node:assert/strict');
const {setTimeout: sleep} = require('node:timers/promises');
const {adminCredentials, assertSafeTarget, makeClient, login, validateServerPaymentSafety} = require('./provision');
const {snapshot, reviewRejected, inspect} = require('./inspect-razorpay');

const reviewedRun = '52798325409-1';
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

async function recover(run, read, submit, pause = sleep) {
  assert.equal(run, reviewedRun);
  const safe = async () => validateServerPaymentSafety(await read('admin/qualification/payment-safety'), 'RAZORPAY');
  await safe();
  const {refunds, entries} = await snapshot(run, read);
  assert.equal(refunds.length, 9);
  assert.equal(refunds.filter(x => x.providerStatus === 'RZP_INVALID_INPUT').length, 1);
  const checked = await reviewRejected(run, refunds, entries, read);
  assert.deepEqual(checked, {
    failedRequests:9, held:1, linked:0, refundEvents:0, providerRows:0, refundedMinor:0,
    signedCapture:true, signedRefund:false, providerCaptured:true
  });
  const {paymentId} = entries[0];
  assert.match(paymentId, uuid);
  await safe();
  // The ordinary admin refund endpoint rechecks the payment lock, state and provider balance.
  // Any ambiguous transport outcome goes to read-only inspection. Never repeat the POST.
  let response;
  try {
    response = await submit('admin/payments/' + paymentId + '/refund?reason=Reviewed%20staging%20test%20refund');
  } catch {
    console.log('RZ_RECOVERY response unavailable, checking ledger only');
  }
  if (response !== undefined) {
    assert.ok(response?.paymentId === paymentId && response.amountMinor === 10000);
    assert.ok(['COMPLETED', 'PROCESSING'].includes(response.status));
  }
  for (let i = 0; i < 20; i++) {
    if (i) await pause(5000);
    try {
      const settled = await inspect(run, read, undefined, true);
      assert.equal(settled.paymentId, paymentId);
      assert.equal(settled.requests, 10);
      console.log('RZ_RECOVERY one matching credit, signed capture and signed refund verified');
      return;
    } catch { /* allow for ledger publication and signed webhook delivery */ }
  }
  throw new Error('Settlement not confirmed');
}

async function main(env) {
  assert.equal(env.RECOVER_REVIEWED_TEST, 'true');
  assert.equal(env.GITHUB_RUN_ATTEMPT, '1');
  assert.equal(env.GITHUB_REF, 'refs/heads/main');
  assert.equal(env.INSPECT_RUN, reviewedRun);
  assert.equal(env.E2E_ENV, 'staging');
  const creds = adminCredentials(env);
  assertSafeTarget(env.E2E_BASE_URL, env, creds.file);
  const client = makeClient(env.E2E_BASE_URL, () => {});
  const {token} = await login(client, creds.email, creds.password, {totpSecret:creds.totpSecret, label:'Admin'});
  const call = method => async path => (await client.api(method, '/api/v1/' + path, {token, ok:[200]})).json;
  await recover(env.INSPECT_RUN, call('GET'), call('POST'));
}
if (require.main === module) main(process.env).catch(() => {
  console.error('Recovery blocked or not verified. Inspect the existing test run read-only before further action.');
  process.exitCode = 1;
});
module.exports = {recover};
