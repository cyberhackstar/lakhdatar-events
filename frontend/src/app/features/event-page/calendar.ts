import type { EventView } from '../../core/api/api.models';

function escapeText(value: string) {
  return value.replace(/\\/g, '\\\\').replace(/\r\n?|\n/g, '\\n').replace(/[,;]/g, '\\$&');
}

// Fold iCalendar content lines at 75 UTF-8 octets, preserving Unicode characters.
function fold(line: string) {
  const encoder = new TextEncoder();
  let bytes = 0, result = '';
  for (const char of line) {
    const length = encoder.encode(char).length;
    if (bytes + length > 75) {
      result += '\r\n ';
      bytes = 1;
    }
    result += char;
    bytes += length;
  }
  return result;
}

function utc(date: Date) { return date.toISOString().replace(/[-:]/g, '').replace(/\.\d{3}/, ''); }

export function calendarFile(e: Pick<EventView, 'id'|'name'|'startsAt'|'endsAt'|'venueName'|'venueAddress'|'city'>, url: string) {
  const start = new Date(e.startsAt);
  const end = e.endsAt && new Date(e.endsAt);
  if (!Number.isFinite(start.getTime())) return null;
  const location = [e.venueName, e.venueAddress, e.city].filter(Boolean).join(', ');
  return [
    'BEGIN:VCALENDAR', 'VERSION:2.0', 'PRODID:-//neelaEvents//Calendar//EN', 'BEGIN:VEVENT',
    'UID:' + escapeText(e.id) + '@events.neelastack.com', 'DTSTAMP:' + utc(new Date()),
    'DTSTART:' + utc(start), ...(end && end > start ? ['DTEND:' + utc(end)] : []),
    'SUMMARY:' + escapeText(e.name), ...(location ? ['LOCATION:' + escapeText(location)] : []),
    'URL:' + url, 'END:VEVENT', 'END:VCALENDAR', ''
  ].map(fold).join('\r\n');
}
