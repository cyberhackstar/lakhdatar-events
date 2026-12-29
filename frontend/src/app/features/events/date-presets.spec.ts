import 'zone.js';
import 'zone.js/testing';
import { describe, expect, it } from 'vitest';
import { dateRange } from './date-presets';

describe('Catalog dates in India', () => {
  it('changes day at midnight IST and includes today in seven days', () => {
    const now = new Date('2026-12-31T18:30:00Z');
    expect(dateRange('Today', now)).toEqual({ from: '2027-01-01', to: '2027-01-01' });
    expect(dateRange('Tomorrow', now).from).toBe('2027-01-02');
    expect(dateRange('Next 7 days', now).to).toBe('2027-01-07');
  });
  it('keeps Sunday in the current weekend', () => {
    expect(dateRange('This weekend', new Date('2027-01-01'))).toEqual({ from: '2027-01-02', to: '2027-01-03' });
    expect(dateRange('This weekend', new Date('2027-01-03'))).toEqual({ from: '2027-01-03', to: '2027-01-03' });
  });
});
