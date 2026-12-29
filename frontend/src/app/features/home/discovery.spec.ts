import 'zone.js';
import 'zone.js/testing';
import { describe, expect, it } from 'vitest';
import type { EventCard } from '../../core/api/api.models';
import { discoverySections } from './discovery';

const event = (id: string, category = 'Music') => ({ id, slug: id, category, salesState: 'AVAILABLE' } as EventCard);

describe('Homepage discovery', () => {
  it('preserves the sales ranking and never repeats a card between shelves', () => {
    const rows = discoverySections([event('a')], [event('a'), event('b'), event('c')], [event('b'), event('a')], []);
    expect(rows.map(r => r.title)).toEqual(['Trending now', 'Upcoming events']);
    expect(rows.flatMap(r => r.cards.map(e => e.id))).toEqual(['b', 'a', 'c']);
  });
  it('recommends available events in saved categories, excluding already saved events', () => {
    const rows = discoverySections([], [event('a'), event('b'), event('c', 'Comedy'),
      {...event('d'), salesState: 'SOLD_OUT'}], [], [event('a')]);
    expect(rows[0].title).toBe('For you');
    expect(rows[0].cards.map(e => e.id)).toEqual(['b']);
    expect(discoverySections([], [], [], [])).toEqual([]);
  });
  it('prioritizes organizer and city matches and explains them without recommending unrelated local events', () => {
    const saved = [{slug:'a',category:'music',city:'Jaipur',organizerSlug:'hall'}];
    const cards = [
      {...event('b'),city:'Mumbai'},
      {...event('c','Theatre'),city:'Jaipur',organizerSlug:'hall'},
      {...event('d','Sports'),city:'Jaipur'},
      {...event('e'),city:'JAIPUR',organizerSlug:'hall'}
    ];
    const personal = discoverySections([],cards,[],saved)[0];
    expect(personal.cards.map(card => card.id)).toEqual(['e','c','b']);
    expect(personal.reasons?.get('c')).toContain('organizer');
    expect(personal.reasons?.get('b')).toBe('More Music events');
    expect(discoverySections([],cards,[],[])[0].title).toBe('Upcoming events');
  });
});
