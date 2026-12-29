import { Component, DestroyRef, inject, RESPONSE_INIT, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { catchError, of, Subscription, switchMap } from 'rxjs';
import { ApiService } from '../../core/api/api.service';
import { ArtistProfile } from '../../core/api/api.models';
import { eventDateTime, safeImage } from '../../core/format';
import { SeoService } from '../../core/seo/seo.service';
import { SiteHeaderComponent } from '../../shared/site-header.component';
import { SiteFooterComponent } from '../../shared/site-footer.component';

@Component({
  standalone: true,
  imports: [RouterLink,SiteHeaderComponent,SiteFooterComponent],
  template: `
    <lk-site-header />
    <main class="container">
      <a routerLink="/events">← Browse events</a>
      @if (profile(); as p) {
        <article>
          @if (photo(p.artist.photoUrl); as src) {
            <img alt="" [src]="src" referrerpolicy="no-referrer" />
          }
          <div>
            <small>{{p.artist.genre}} · Presented by {{p.organizer}}</small>
            <h1>{{p.artist.name}}</h1>
            <p>{{p.artist.bio}}</p>
          </div>
        </article>
        <section>
          <h2>Follow {{p.artist.name}}</h2>
          <p>Get an email when {{p.organizer}} announces a new show with this artist. Unsubscribe anytime.</p>
          @if (!done()) {
            <form (submit)="$event.preventDefault(); follow(p.artist.id,email.value)">
              <input #email type="email" aria-label="Email address" placeholder="Email address" required maxlength="254" autocomplete="email" />
              <button [disabled]="busy()">{{busy() ? 'Sending…' : 'Follow by email'}}</button>
            </form>
          }
          <div role="status">{{notice()}}</div>
        </section>
        <h2>Upcoming shows</h2>
        @for (show of p.shows; track show.slug) {
          <a class="show" [routerLink]="['/events',show.slug]">
            <strong>{{show.name}} →</strong>
            <span>{{date(show.startsAt,show.timezone)}} · {{show.venue}} {{show.city}}</span>
          </a>
        } @empty { <p>No upcoming shows announced yet.</p> }
      } @else { <p role="status">{{status()}}</p> }
    </main>
    <lk-site-footer />
  `,
  styles: [`
    main{max-width:920px;margin:40px auto 80px;line-height:1.55;overflow-wrap:anywhere}
    article,.show,form{display:flex;align-items:center;gap:18px;flex-wrap:wrap}
    article{margin:30px 0;gap:32px}article div{flex:1 1 300px}
    img{width:min(100%,240px);aspect-ratio:1;object-fit:cover;border-radius:24px}
    h1{font-size:clamp(2rem,6vw,4rem);line-height:1.1;margin:10px 0}
    a,small,[role=status]{color:var(--gold,#f7d18b)}
    section{background:linear-gradient(120deg,#401d36,#19151d);padding:clamp(18px,4vw,34px);border-radius:24px;margin-bottom:38px;color:white}
    h2{margin:0}form{gap:10px}input,button{border-radius:12px;padding:14px;border:1px solid #967881;font:inherit}
    input{flex:1 1 220px;min-width:0;background:#19151d;color:white}
    button{background:#f7d18b;color:#201320;cursor:pointer;font-weight:700}
    .show{justify-content:space-between;padding:22px 0;border-bottom:1px solid var(--line)}span{color:#dbd3dd}
  `]
})
export class ArtistComponent {
  readonly profile = signal<ArtistProfile|null>(null);
  readonly status = signal('');
  readonly date = eventDateTime;
  readonly photo = safeImage;
  readonly done = signal(false);
  readonly busy = signal(false);
  readonly notice = signal('');
  private api = inject(ApiService);
  private pending?: Subscription;

  constructor() {
    const seo = inject(SeoService);
    const response = inject(RESPONSE_INIT,{optional:true});
    inject(DestroyRef).onDestroy(()=>this.pending?.unsubscribe());
    inject(ActivatedRoute).paramMap.pipe(switchMap(params=>{
      this.pending?.unsubscribe();
      this.profile.set(null);
      this.status.set('Loading artist…');
      this.busy.set(false);
      this.done.set(false);
      this.notice.set('');
      return this.api.artist(params.get('id')!).pipe(catchError(err=>{
        const missing = err.status===404 || err.status===400;
        if (response) response.status = missing ? 404 : 503;
        this.status.set(missing ? 'Artist profile unavailable.' : 'Unable to load this artist. Try again later.');
        seo.set({title:'Artist unavailable · neelaEvents',description:this.status(),path:'/events',noindex:true});
        return of(null);
      }));
    }),takeUntilDestroyed()).subscribe(p=>{
      this.profile.set(p);
      if (p) seo.set({title:p.artist.name+' · Shows | neelaEvents',description:p.artist.bio.slice(0,160),path:'/artists/'+p.artist.id});
    });
  }

  follow(id:string,email:string) {
    if (this.busy() || this.done()) return;
    this.busy.set(true);
    this.notice.set('');
    this.pending=this.api.followArtist(id,email.trim()).subscribe({
      next:()=>{
        this.busy.set(false);
        this.done.set(true);
        this.notice.set('New follower? Check your inbox and confirm within 24 hours. Existing follows stay active.');
      },
      error:err=>{
        this.busy.set(false);
        this.notice.set(err.error?.message || 'Could not start your follow. Try again later.');
      }
    });
  }
}
