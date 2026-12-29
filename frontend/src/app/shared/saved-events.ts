import { Component, Injectable, afterNextRender, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';

export type SavedEvent = { name: string; slug: string; category?: string; city?: string; organizerSlug?: string };
const key = 'lk_saved_events_v1';

@Injectable({ providedIn: 'root' })
export class SavedEvents {
  readonly items = signal<SavedEvent[]>([]);
  readonly temporary = signal(false);

  constructor() {
    afterNextRender(() => {
      try {
        const data: unknown = JSON.parse(localStorage.getItem(key) || '[]');
        if (Array.isArray(data)) {
          this.items.set(data.filter(e => typeof e?.name === 'string' && typeof e.slug === 'string'
            && /^[\w-]+$/.test(e.slug)).slice(0, 50));
        }
      } catch { this.temporary.set(true); }
    });
  }

  has(slug: string) { return this.items().some(e => e.slug === slug); }

  toggle(event: SavedEvent & {organizer?: {slug:string} | null}) {
    const { name, slug, category, city } = event;
    const organizerSlug = event.organizerSlug ?? event.organizer?.slug;
    this.items.update(items => this.has(slug)
      ? items.filter(e => e.slug !== slug)
      : [{ name, slug, category, city, organizerSlug }, ...items].slice(0, 50));
    try { localStorage.setItem(key, JSON.stringify(this.items())); }
    catch { this.temporary.set(true); }
  }
}

@Component({
  selector: 'lk-saved-events',
  standalone: true,
  imports: [RouterLink],
  template: `
    @if (saved.items().length) {
      <details>
        <summary>Saved events ({{ saved.items().length }})</summary>
        <small>{{ saved.temporary() ? 'Available in this tab until refresh' : 'Last 50 saves on this browser' }} · Open an event to check availability</small>
        @for (e of saved.items(); track e.slug) {
          <div>
            <a [routerLink]="['/events', e.slug]">{{ e.name }}</a>
            <button type="button" [attr.aria-label]="'Remove ' + e.name" (click)="saved.toggle(e)">Remove</button>
          </div>
        }
      </details>
    }
  `,
  styles: [`
    :host{display:block;width:min(100%,640px);min-width:0}
    details{margin-bottom:16px;color:var(--gold-2)}
    summary{cursor:pointer;padding:12px 0;font-weight:600}
    small{color:var(--muted)}
    div{display:flex;align-items:center;justify-content:space-between;gap:12px;border-bottom:1px solid var(--line)}
    a{padding:12px 0;overflow-wrap:anywhere;color:var(--text)}
    button{background:none;border:0;color:inherit;cursor:pointer;min-height:44px}
  `]
})
export class SavedEventsComponent {
  readonly saved = inject(SavedEvents);
}
