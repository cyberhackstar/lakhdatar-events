import { Component, DestroyRef, inject, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { map, Subscription, switchMap } from 'rxjs';
import { ApiService } from '../../core/api/api.service';
import { EventView, GroupPlan, TicketTypeView } from '../../core/api/api.models';
import { eventDateTime, rupees } from '../../core/format';
import { BookingStoreService } from '../../shared/booking-store.service';

export function canJoin(event:EventView,type:TicketTypeView,expiresAt:string,now=Date.now()) {
  return Date.parse(expiresAt)>now && ['AVAILABLE','SELLING_FAST'].includes(event.salesState || '')
    && type.status==='ACTIVE' && !type.seatsPerRow && type.minPerOrder===1 && type.availableQuantity>0
    && (!type.saleStartsAt || Date.parse(type.saleStartsAt)<=now)
    && (!type.saleEndsAt || Date.parse(type.saleEndsAt)>now);
}

@Component({
  standalone:true, imports:[RouterLink],
  template:`
    <main>
      <a routerLink="/events">neelaEvents</a>
      <h1>Group booking</h1>
      @if (data(); as d) {
        <article>
          <a [routerLink]="['/events',d.event.slug]">{{d.event.name}} ↗</a>
          <p>{{date(d.event.startsAt,d.event.timezone)}} · {{d.event.venueName}}</p>
          <h2>{{d.type.name}} · {{money(d.type.priceMinorUnits,d.event.currency)}} each</h2>
          <p>Pick one open spot and pay for your own ticket. Each booking is independent. Prices and availability can change until checkout. A shared link holds no tickets.</p>
          <label for="invite">Private link · expires {{date(d.plan.expiresAt,d.event.timezone)}} (event time)</label>
          <input id="invite" #link readonly [value]="url(d.plan)" (focus)="link.select()" />
          <div><button (click)="copy(link)">Copy link</button>
            @if (shareable) { <button (click)="share(d.plan)">Share with friends</button> }
          </div>
          <small>Anyone with this link can choose a spot and see booking progress. Share only with your group.</small>
          <p role="status">{{notice()}}</p>
        </article>
        <div><h2>{{confirmed(d.plan)}} of {{d.plan.spots.length}} confirmed</h2>
          <button class="quiet" (click)="refresh()">Refresh</button></div>
        @if (!available(d.event,d.type,d.plan.expiresAt)) {
          <p>Tickets are currently unavailable. Refresh to check again.</p>
        }
        @for (state of d.plan.spots; track $index) {
          <section>
            <strong>Spot {{$index+1}}</strong>
            @if (state==='OPEN') {
              <button [disabled]="!available(d.event,d.type,d.plan.expiresAt)" (click)="join($index)">Choose spot {{$index+1}}</button>
            } @else if (state==='CONFIRMED') { <span>✓ Confirmed</span> }
            @else { <em>Payment pending</em> }
          </section>
        }
        <p>Already started paying? <a routerLink="/recover">Recover your order</a> before choosing another spot.</p>
      } @else {
        <p role="status">{{notice()}}</p>
        @if (retry()) { <button (click)="refresh()">Try again</button> }
      }
    </main>
  `,
  styles:[`
    main{max-width:680px;padding:32px 18px 80px;margin:auto;line-height:1.55;overflow-wrap:anywhere}
    a,label{color:#f6ce83;font-weight:700}h1{font-size:clamp(2rem,6vw,3rem);margin:18px 0}
    h2{font-size:1.18rem;margin:0}article{padding:22px;color:#fffbf5;border-radius:22px;background:linear-gradient(130deg,#462139,#21182b);margin-bottom:24px}
    article a{font-size:1.45rem}article p,small{color:#e8dfe8}small{display:block;margin-top:12px}
    input,button{border-radius:12px;border:1px solid #f6ce8370;font:inherit;padding:11px 14px}
    input{box-sizing:border-box;width:100%;margin:10px 0;background:#160e1c;color:#fff}
    button{background:#f6ce83;color:#251226;font-weight:700;cursor:pointer}button:disabled{opacity:.55}
    .quiet{background:transparent;color:#f6ce83}section,div{display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap}
    article div{justify-content:flex-start}section{padding:16px 0;border-bottom:1px solid #8885}
    span{color:#80d498}em{color:#f6ce83}
  `]
})
export class GroupComponent {
  private api=inject(ApiService);
  private booking=inject(BookingStoreService);
  private router=inject(Router);
  private invite='';
  private request?:Subscription;
  readonly data=signal<{plan:GroupPlan;event:EventView;type:TicketTypeView}|null>(null);
  readonly notice=signal('');
  readonly retry=signal(false);
  readonly shareable=typeof navigator!=='undefined' && !!navigator.share;
  readonly date=eventDateTime;
  readonly money=rupees;
  readonly available=canJoin;

  constructor() {
    inject(DestroyRef).onDestroy(()=>this.request?.unsubscribe());
    inject(ActivatedRoute).fragment.pipe(takeUntilDestroyed()).subscribe(value=>{
      this.invite=value || '';
      this.refresh();
    });
  }

  refresh() {
    this.request?.unsubscribe();
    this.data.set(null);
    this.retry.set(false);
    if (!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(this.invite)) {
      this.notice.set('Open the complete group link shared with you.');
      return;
    }
    this.notice.set('Checking group availability…');
    this.request=this.api.group(this.invite).pipe(
      switchMap(plan=>this.api.event(plan.slug,true).pipe(map(event=>({plan,event}))))
    ).subscribe({
      next:({plan,event})=>{
        const type=event.ticketTypes.find(t=>t.id===plan.ticketTypeId);
        if (!type) { this.notice.set('This ticket section is no longer available.'); return; }
        this.data.set({plan,event,type});
        this.notice.set('');
      },
      error:err=>{
        this.notice.set(err.error?.message || 'Unable to load this group. Please try again.');
        this.retry.set(true);
      }
    });
  }

  confirmed(plan:GroupPlan) { return plan.spots.filter(s=>s==='CONFIRMED').length; }
  url(plan:GroupPlan) { return location.origin+'/group#'+plan.invite; }
  async copy(input:HTMLInputElement) {
    try { await navigator.clipboard.writeText(input.value); this.notice.set('Link copied.'); }
    catch { input.select(); this.notice.set('Copy the selected link to share it.'); }
  }
  async share(plan:GroupPlan) {
    try { await navigator.share({title:'Join my group on neelaEvents',url:this.url(plan)}); }
    catch { this.notice.set('You can also copy the link.'); }
  }
  join(index:number) {
    const d=this.data();
    if (!d || d.plan.spots[index]!=='OPEN') return;
    if (!canJoin(d.event,d.type,d.plan.expiresAt)) { this.refresh(); return; }
    this.booking.setEvent(d.event);
    this.booking.setCart([{ticketTypeId:d.type.id,quantity:1,group:{invite:d.plan.invite,spot:index+1}}]);
    this.router.navigate(['/checkout'],{queryParams:{slug:d.event.slug}});
  }
}
