import 'zone.js';
import 'zone.js/testing';
import { describe,expect,it } from 'vitest';
import { GateRoster, GateSnapshot, targetLane } from './offline-queue';

describe('Offline gate roster',()=>{
  const sample:GateSnapshot={lease:'test',lane:2,lanes:3,issuedAt:'2030-01-01T00:00:00Z',expiresAt:'2030-01-01T00:05:00Z',roster:[]};
  it('routes by unsigned first byte across all 16 lanes',()=>{
    for(let i=0;i<256;i++) expect(targetLane(i.toString(16).padStart(2,'0'),16)).toBe(i%16+1);
  });
  it('subtracts network delay and closes on expiry',async()=>{
    const roster=new GateRoster(sample,300001);
    expect(roster.remaining()).toBe(0);
    expect(await roster.verify('ignored','scope')).toContain('expired');
  });
  it('rejects malformed input and redirects other lanes before validation',async()=>{
    const roster=new GateRoster(sample,20);
    expect(await roster.verify('unknown','scope')).toContain('Invalid');
    const other='LK1.ff000000-0000-0000-0000-000000000000.'+'x'.repeat(43);
    expect(await roster.verify(other,'scope')).toContain('lane 1');
  });
});
