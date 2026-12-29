import 'zone.js';
import 'zone.js/testing';
import { describe,expect,it } from 'vitest';
import { validDemandRule } from './demand-panel.component';

describe('Demand price rules',()=>{
  const r={stepAt:50,stepPrice:12000,capAt:80,capPrice:15000};
  it('requires two distinct attainable thresholds',()=>{
    expect(validDemandRule(10000,r)).toBe(true);
    for(const capAt of [50,100,80.5]) expect(validDemandRule(10000,{...r,capAt})).toBe(false);
  });
  it('enforces the floor and ceiling',()=>{
    expect(validDemandRule(12000,r)).toBe(false);
    expect(validDemandRule(10000,{...r,capPrice:12000})).toBe(false);
    expect(validDemandRule(10000,{...r,capPrice:1000000001})).toBe(false);
  });
});
