export const presets = ['Today', 'Tomorrow', 'This weekend', 'Next 7 days'] as const;

// Match PublicEventController's inclusive India calendar dates, even for overseas visitors.
export function dateRange(preset: typeof presets[number], now = new Date()) {
  const day = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Kolkata' }).format(now);
  const midnight = new Date(day + 'T00:00:00Z');
  const offset = (days: number) => new Date(midnight.getTime() + days * 86400000).toISOString().slice(0, 10);
  const sunday = (7 - midnight.getUTCDay()) % 7;
  switch (preset) {
    case 'Today': return { from: day, to: day };
    case 'Tomorrow': return { from: offset(1), to: offset(1) };
    case 'This weekend': return { from: offset(Math.max(0, sunday - 1)), to: offset(sunday) };
    case 'Next 7 days': return { from: day, to: offset(6) };
  }
}
