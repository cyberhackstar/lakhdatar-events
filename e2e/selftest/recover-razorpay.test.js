'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {recover} = require('../support/recover-razorpay-test');
const {inspect} = require('../support/inspect-razorpay');
const {makeClient} = require('../support/provision');

const run = '52798325409-1';
function fixture() {
  const event = {name:'Enterprise E2E ' + run, slug:'rzptest-' + run, id:'test'};
  const row = {eventName:event.name, orderNumber:'example', paymentId:'be44fe5b-b74e-485c-a960-83bcd89157d0',
    currency:'INR', amountMinor:10000};
  const f = {
    safe:{environment:'staging', safeForE2E:true, razorpayMode:'test'},
    review:{failedRequests:9, held:1, linked:0, refundEvents:0, providerRows:0, refundedMinor:0,
      signedCapture:true, signedRefund:false, providerCaptured:true},
    refunds:Array.from({length:9}, (_,i) => ({...row, status:'FAILED', refundId:'attempt'+i,
      providerStatus:i===8 ? 'RZP_INVALID_INPUT' : null})),
    ledger:[{...row,entryType:'SALE'}], receipt:{captured:true, refunded:true}, writes:0
  };
  const page = items => ({page:0, totalPages:1, total:items.length, items});
  f.read = async path => {
    if (path.endsWith('payment-safety')) return f.safe;
    if (path.startsWith('admin/events/cursor?')) return {items:[event]};
    if (path.startsWith('finance/refunds?')) return page(f.refunds);
    if (path.startsWith('finance/ledger?')) return page(f.ledger);
    if (path.endsWith('/rejected/'+run)) return f.review;
    if (path.startsWith('admin/events/test/orders?')) return {items:[{orderNumber:row.orderNumber,orderId:'test'}]};
    if (path.endsWith('/razorpay/test')) return f.receipt;
    throw new Error('unexpected read');
  };
  f.submit = async path => {
    f.writes++;
    assert.ok(path.startsWith('admin/payments/'+row.paymentId+'/refund?reason='));
    f.refunds.unshift({...row, status:'COMPLETED', providerStatus:'processed', refundId:'final'});
    f.ledger.push({...row,entryType:'REFUND',amountMinor:-10000,refundId:'final'});
    return {...row,status:'COMPLETED'};
  };
  return f;
}
const tick = async () => {};
test('one reviewed test retry, an independently verified credit and no second write', async () => {
  const f = fixture();
  await recover(run,f.read,f.submit,tick);
  await assert.rejects(recover(run,f.read,f.submit,tick));
  assert.equal(f.writes,1);
  await inspect(run,f.read,undefined,true);
  await assert.rejects(inspect(run,f.read));
});
test('refuses the wrong target or any change to the reviewed state', async () => {
  for (const change of [
    f=>f.safe.razorpayMode='live', f=>f.safe.environment='production', f=>f.safe.safeForE2E=false,
    f=>f.refunds[0].paymentId='other', f=>f.ledger[0].currency='USD', f=>f.refunds.pop(),
    f=>f.review.held=0, f=>f.review.linked=1, f=>f.review.providerRows=1, f=>f.review.refundedMinor=1,
    f=>f.review.refundEvents=1, f=>f.review.signedCapture=false, f=>f.review.signedRefund=true,
    f=>f.review.providerCaptured=false, f=>f.refunds[8].providerStatus='RZP_LOW_BALANCE',
    f=>f.refunds[0].refundId=f.refunds[1].refundId, f=>f.refunds[0].status='PROCESSING'
  ]) {
    const f=fixture();
    change(f);
    await assert.rejects(recover(run,f.read,f.submit,tick));
    assert.equal(f.writes,0);
  }
  const f=fixture();
  await assert.rejects(recover('111-1',f.read,f.submit,tick));
  assert.equal(f.writes,0);
});
test('a lost POST response is reconciled by reads only', async () => {
  const f=fixture();
  await recover(run,f.read,async path=>{await f.submit(path); throw Error('transport');},tick);
  assert.equal(f.writes,1);
});
test('an unsigned refund, second completion, wrong amount or mixed history fails verification', async () => {
  for (const change of [
    f=>f.receipt.refunded=false, f=>f.refunds[1].status='COMPLETED',
    f=>f.refunds[1].orderNumber='other', f=>f.ledger[1].amountMinor=-99, f=>f.ledger.push(f.ledger[1])
  ]) {
    const f=fixture();
    await f.submit('admin/payments/'+f.ledger[0].paymentId+'/refund?reason=test');
    change(f);
    await assert.rejects(inspect(run,f.read,undefined,true));
  }
});
test('the staging API client rejects redirects and never repeats a failed POST', async t => {
  const fetch = t.mock.method(globalThis,'fetch', async () => { throw Error('no response'); });
  const client=makeClient('https://staging-events.neelastack.com',()=>{});
  await assert.rejects(client.api('POST','/api/v1/example',{retrySafe:true}));
  assert.equal(fetch.mock.callCount(),1);
  assert.equal(fetch.mock.calls[0].arguments[1].redirect,'error');
});
