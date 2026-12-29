import { Component, computed, inject, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { Subject, catchError, distinctUntilChanged, combineLatest, map, of, startWith, switchMap, tap, timeout } from 'rxjs';
import { ApiService } from '../../core/api/api.service';
import { EventCard, Facets } from '../../core/api/api.models';
import { eventDateTime, rupees, safeImage } from '../../core/format';
import { SeoService } from '../../core/seo/seo.service';
import { environment } from '../../../environments/environment';
import { EventCardComponent } from '../../shared/event-card.component';
import { SavedEvents, SavedEventsComponent } from '../../shared/saved-events';
import { SiteHeaderComponent } from '../../shared/site-header.component';
import { SiteFooterComponent } from '../../shared/site-footer.component';
import { StatePanelComponent } from '../../shared/state-panel.component';
import { dateRange, presets } from '../events/date-presets';
import { discoverySections } from './discovery';

@Component({
  selector: 'lk-home', standalone: true,
  imports: [SavedEventsComponent, RouterLink, EventCardComponent, SiteHeaderComponent, SiteFooterComponent, StatePanelComponent],
  templateUrl: './home.component.html',
  styleUrl: './home.component.css'
})
export class HomeComponent {
  private readonly api = inject(ApiService);
  private readonly router = inject(Router);
  private readonly saved = inject(SavedEvents);
  private readonly retry = new Subject<void>();
  readonly city = signal('');
  readonly state = signal<'loading' | 'ready' | 'error'>('loading');
  readonly facets = signal<Facets>({ categories: [], cities: [] });
  readonly featured = signal<EventCard[]>([]);
  readonly upcoming = signal<EventCard[]>([]);
  readonly trending = signal<EventCard[]>([]);
  readonly sections = computed(() => discoverySections(this.featured(), this.upcoming(), this.trending(), this.saved.items()));
  readonly hero = computed(() => this.featured()[0] ?? this.trending()[0] ?? this.upcoming()[0]);
  readonly organizerName = computed(() => {
    const names = new Set([...this.featured(), ...this.upcoming(), ...this.trending()].map(e => e.organizerName));
    return names.size === 1 ? [...names][0] : null;
  });
  readonly presets = presets;
  readonly image = safeImage;
  readonly date = eventDateTime;
  readonly price = rupees;

  constructor() {
    inject(SeoService).set({
      title: 'neelaEvents — Book tickets for live events',
      description: 'Find live events by city, date and category. Save your favourites and book digital tickets.',
      path: '/',
      jsonLd: { '@context': 'https://schema.org', '@type': 'WebSite', name: environment.platformName, url: environment.siteUrl,
        potentialAction: { '@type': 'SearchAction', target: environment.siteUrl + '/events?q={search_term_string}', 'query-input': 'required name=search_term_string' } }
    });
    this.api.eventFacets().pipe(takeUntilDestroyed(), timeout(3000), catchError(() => of({ cities: [], categories: [] })))
      .subscribe(f => this.facets.set(f));
    const city$ = inject(ActivatedRoute).queryParamMap.pipe(
      map(params => (params.get('city') || '').trim().slice(0, 120)), distinctUntilChanged()
    );
    city$.pipe(
      switchMap(city => this.retry.pipe(startWith(null), map(() => city))),
      tap(city => {
        this.city.set(city);
        this.state.set('loading');
        this.featured.set([]);
        this.upcoming.set([]);
        this.trending.set([]);
      }),
      switchMap(city => combineLatest({
        upcoming: this.api.events({ city: city || undefined, size: 24 }).pipe(timeout(5000), catchError(() => of(null)), startWith(undefined)),
        featured: (city ? this.api.events({ city, featured: true, size: 3 }) : this.api.featuredEvents(3))
          .pipe(timeout(3500), catchError(() => of(null)), startWith(undefined)),
        trending: this.api.trendingEvents(city).pipe(timeout(2500), catchError(() => of([])), startWith(undefined))
      })),
      takeUntilDestroyed()
    ).subscribe(({ featured, upcoming, trending }) => {
      this.featured.set(featured?.items ?? []);
      this.upcoming.set(upcoming?.items ?? []);
      this.trending.set(Array.isArray(trending) ? trending : []);
      // Show the first usable collection immediately. Only declare empty or failed after all sources settle.
      if (this.sections().length) this.state.set('ready');
      else if (upcoming!==undefined && featured!==undefined && trending!==undefined)
        this.state.set(upcoming===null ? 'error' : 'ready');
    });
  }

  reload() { this.retry.next(); }
  choose(city: string) { this.router.navigate(['/'], { queryParams: { city: city || null } }); }
  search(q: string, preset?: typeof presets[number]) {
    this.router.navigate(['/events'], { queryParams: {
      city: this.city() || null, q: q.trim() || null, ...(preset ? dateRange(preset) : {})
    } });
  }
}
