import type { EventCard } from '../../core/api/api.models';
import { canBook } from '../../core/format';

export function discoverySections(featured: EventCard[], upcoming: EventCard[], trending: EventCard[],
    saved: {slug: string; category?: string}[]) {
  const seen = new Set<string>();
  function take(cards: EventCard[], limit: number) {
    const result: EventCard[] = [];
    for (const card of cards) {
      if (seen.has(card.id)) continue;
      seen.add(card.id);
      result.push(card);
      if (result.length === limit) break;
    }
    return result;
  }
  const categories = new Set(saved.map(e => e.category).filter(Boolean));
  const savedSlugs = new Set(saved.map(e => e.slug));
  const pool = [...upcoming, ...featured];
  return [
    { title: 'Trending now', caption: 'Most online tickets issued in the last 7 days', cards: take(trending, 3) },
    { title: 'For you', caption: 'Based on categories you saved on this browser', cards: take(pool.filter(e =>
      canBook(e.salesState) && categories.has(e.category) && !savedSlugs.has(e.slug)), 3) },
    { title: 'Featured events', caption: 'In the spotlight', cards: take(featured, 3) },
    { title: 'Upcoming events', caption: 'On the calendar', cards: take(upcoming, 9) }
  ].filter(section => section.cards.length);
}
