'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {inspect, history} = require('../support/inspect-razorpay');
const run = '123456-1';
const event = {name:'Enterprise E2E ' + run,slug:'rzptest-' + run,id:'event'};
const sale = {eventName:event.name,paymentId:'payment',orderNumber:'order',currency:'INR',amountMinor:10000,entryType:'SALE'};
const refund = {...sale,refundId:'refund',status:'COMPLETED',providerStatus:'processed'};
function reader({refunded=true,refundId='refund',copies=1} = {}) {
  const responses = [
    {items:[event]}, {page:0,total:copies,totalPages:1,items:Array(copies).fill(refund)},
    {page:0,total:2,totalPages:1,items:[sale,{...sale,entryType:'REFUND',amountMinor:-10000,refundId}]},
    {items:[{orderNumber:'order',orderId:'uuid'}]}, {captured:true,refunded}
  ];
  return async () => responses.shift();
}
test('matches one refund and both receipts', () => inspect(run, reader()));
test('rejects an unsigned or missing result', () => assert.rejects(inspect(run, reader({refunded:false}))));
test('rejects another refund in the ledger', () => assert.rejects(inspect(run, reader({refundId:'other'}))));
test('rejects duplicate requests', () => assert.rejects(inspect(run, reader({copies:2}))));
test('rejects invalid run identifiers', () => assert.rejects(inspect('../', reader())));
test('only a matched payment permits further staging diagnostics', async () => {
  let matches = 0;
  const mark = () => { matches++; };
  await assert.rejects(inspect(run, reader({copies:2}), mark));
  assert.equal(matches, 0);
  await assert.rejects(inspect(run, reader({refunded:false}), mark));
  assert.equal(matches, 1);
});

test('history separates rejected requests from actual ledger credits without identifiers', () => {
  const failed = {...refund,status:'FAILED',providerStatus:'RZP_LOW_BALANCE'};
  const untrusted = {...refund,status:'private-value',providerStatus:{private:true}};
  assert.deepEqual(history([failed,failed,untrusted],[sale]), {
    requests:3,statuses:{FAILED:2,UNKNOWN:1},provider:{RZP_LOW_BALANCE:2,UNKNOWN:1},sales:1,credits:0
  });
});
test('incomplete history cannot pass or authorize host diagnostics', async () => {
  for (const endpoint of ['refunds', 'ledger']) {
    const read = reader();
    let matches = 0;
    await assert.rejects(inspect(run, async path => {
      const result = await read();
      if (path.startsWith('finance/' + endpoint)) result.totalPages = 2;
      return result;
    }, () => { matches++; }));
    assert.equal(matches,0);
  }
});
test('historical rejection review is read-only, redacted and never passes a failed payment', async () => {
  const failed = {...refund, status:'FAILED'};
  async function attempt(rows, ledger, historical) {
    const result = [{items:[event]}, ...[rows,ledger].map(items => ({items,page:0,total:items.length,totalPages:1}))];
    const paths = [];
    const output = [];
    const log = console.log;
    console.log = line => output.push(line);
    try {
      await assert.rejects(inspect(run, async path => {
        paths.push(path);
        return result.shift() || {failedRequests:2,held:1,linked:0,refundEvents:0,providerRows:0,
          refundedMinor:0,signedCapture:true,signedRefund:false,providerCaptured:true,extra:'untrusted'};
      }, () => assert.fail('no host access'), historical));
    } finally { console.log = log; }
    assert.ok(output.every(x => !x.includes('untrusted')));
    return {paths,output};
  }
  const rows = [failed,{...failed,refundId:'second'}];
  const valid = await attempt(rows,[sale],true);
  assert.equal(valid.paths.at(-1), 'admin/qualification/razorpay/rejected/' + run);
  assert.match(valid.output.at(-1), /^RZ_REJECTED_REVIEW /);
  for (const args of [[rows,[sale],false],[[failed,failed],[sale],true],
    [[failed,{...rows[1],paymentId:'other'}],[sale],true],[rows,[sale,sale],true],
    [[failed,{...rows[1],status:'PROCESSING'}],[sale],true]]) {
    assert.equal((await attempt(...args)).paths.length,3);
  }
});
