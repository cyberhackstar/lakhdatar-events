import 'zone.js';
import 'zone.js/testing';
import { describe,expect,it } from 'vitest';
import type { Settlement } from '../../core/api/api.models';
import { settlementCsv } from './settlement-export';

describe('Settlement CSV',()=>{
  it('escapes spreadsheet formulas and preserves paise and negative balances',()=>{
    const csv=settlementCsv([{eventId:'event',event:' =1+2',organizer:'A, "B"',eventStatus:'COMPLETED',
      currency:'INR',grossMinor:10001,refundsMinor:1,netMinor:10000,rateBps:750,commissionMinor:750,
      payableMinor:9250,paidMinor:9300,balanceMinor:-50,pending:0,discrepancies:0,status:'ADJUSTMENT',
      reference:'REF123',recordedAt:null} satisfies Settlement]);
    expect(csv).toContain("' =1+2");
    expect(csv).toContain('"A, ""B"""');
    expect(csv).toContain('100.01,0.01,100.00,7.50,7.50,92.50,93.00,-0.50');
  });
});
