import type { EventCard } from '../../core/api/api.models';
import type { SavedEvent } from '../../shared/saved-events';
import { canBook } from '../../core/format';

type Preference = Omit<SavedEvent, 'name'>;
type Shelf = {title: string; caption: string; cards: EventCard[]; reasons?: Map<string,string>};

function key(value?: string) {
  return typeof value === 'string' ? value.trim().toLowerCase() : '';
}

function rank(card: EventCard, saved: Preference[]) {
  let score = 0, category = false, organizer = false, local = false;
  for (const item of saved) {
    const sameType = !!key(item.category) && key(item.category) === key(card.category);
    const sameHost = !!key(item.organizerSlug) && key(item.organizerSlug) === key(card.organizerSlug);
    if (!sameType && !sameHost) continue;
    const sameCity = !!key(item.city) && key(item.city) === key(card.city);
    score += (sameType ? 3 : 0) + (sameHost ? 4 : 0) + (sameCity ? 2 : 0);
    category ||= sameType;
    organizer ||= sameHost;
    local ||= sameCity;
  }
  const reason = organizer ? 'From the organizer of a saved event' : category ? 'More ' + card.category + ' events' : '';
  return {card, score, reason:reason + (local ? ' in ' + card.city : '')};
}

export function discoverySections(featured: EventCard[], upcoming: EventCard[], trending: EventCard[],
    saved: Preference[]): Shelf[] {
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
  const savedSlugs = new Set(saved.map(e => e.slug));
  const ranked = [...upcoming, ...featured]
    .filter(e => canBook(e.salesState) && !savedSlugs.has(e.slug))
    .map(e => rank(e,saved))
    .filter(match => match.score > 0)
    .sort((a,b) => b.score - a.score);
  return [
    { title: 'Trending now', caption: 'Most online tickets issued in the last 7 days', cards: take(trending, 3) },
    { title: 'For you', caption: 'Based on events you saved in this browser',
      cards: take(ranked.map(match => match.card),3),
      reasons: new Map(ranked.map(match => [match.card.id,match.reason] as const)) },
    { title: 'Featured events', caption: 'In the spotlight', cards: take(featured, 3) },
    { title: 'Upcoming events', caption: 'On the calendar', cards: take(upcoming, 9) }
  ].filter(section => section.cards.length);
}
