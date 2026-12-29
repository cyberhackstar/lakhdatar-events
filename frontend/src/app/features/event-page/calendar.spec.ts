import 'zone.js';
import 'zone.js/testing';
import { describe, expect, it } from 'vitest';
import { calendarFile } from './calendar';

describe('Event calendar export', () => {
  const event = { id: 'abc', startsAt: '2027-01-01T01:00:00+05:30', name: 'संगीत'.repeat(14) + '\r\nEND:VEVENT', venueName: 'Hall, Jaipur' };
  it('escapes text, preserves Unicode and converts to UTC', () => {
    const file = calendarFile(event, 'https://example.org/events/live')!;
    expect(file).toContain('DTSTART:20261231T193000Z');
    expect(file).toContain('LOCATION:Hall\\, Jaipur');
    expect(file).not.toContain('DTEND:');
    expect(file.replace(/\r\n /g, '')).toContain('संगीत'.repeat(14) + '\\nEND:VEVENT');
    for (const line of file.split('\r\n')) expect(new TextEncoder().encode(line).length).toBeLessThanOrEqual(75);
  });
  it('omits invalid dates and preserves a supplied end time', () => {
    expect(calendarFile({ ...event, startsAt: 'bad' }, '')).toBeNull();
    expect(calendarFile({ ...event, endsAt: '2027-01-01T03:00:00Z' }, '')).toContain('DTEND:20270101T030000Z');
  });
});
