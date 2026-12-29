import { DatePipe } from '@angular/common';
import { Component, Input, OnChanges, OnDestroy, SimpleChanges, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { of, Subscription, switchMap } from 'rxjs';
import { AdminEventView, DemandDashboard, DemandRule } from '../../core/api/api.models';
import { ApiService } from '../../core/api/api.service';
import { rupees } from '../../core/format';

export function validDemandRule(base:number,r:DemandRule) {
  return [r.stepAt,r.capAt,r.stepPrice,r.capPrice].every(Number.isSafeInteger)
    && r.stepAt>=1 && r.stepAt<r.capAt && r.capAt<=99
    && r.stepPrice>base && r.capPrice>r.stepPrice && r.capPrice<=1000000000;
}

@Component({
  selector:'lk-demand-panel',standalone:true,imports:[FormsModule,DatePipe],
  template:`
    <section>
      <h2>Dynamic pricing</h2>
      <p>Set two increases for one section. Confirmed tickets, including complimentary passes, count toward each threshold. Temporary holds do not count.</p>
      <div class="tools">
        <label>Section
          <select [ngModel]="section" (ngModelChange)="select($event)" [disabled]="busy()">
            @for (t of event.ticketTypes; track t.id) { <option [value]="t.id">{{t.name}}</option> }
          </select>
        </label>
        <button type="button" [disabled]="busy()" (click)="refresh()">Refresh</button>
      </div>
      <p role="status">{{notice()}}</p>
      @if (data(); as d) {
        <div class="stats">
          <div>Current price<strong>{{money(d.currentMinor)}}</strong></div>
          <div>Regular price<strong>{{money(d.baseMinor)}}</strong></div>
          <div>Issued<strong>{{d.sold}} / {{d.capacity}}</strong></div>
          <div>Price ceiling<strong>{{d.rule ? money(d.rule.capPrice) : 'Off'}}</strong></div>
        </div>
        <p>Regular price is the floor before discounts. Early-bird pricing takes priority and coupons can lower the total. Existing payment holds keep their price.</p>
        @if (!locked) {
          <form #form="ngForm" (ngSubmit)="apply(d)">
            <fieldset [disabled]="busy()">
              <legend>Inventory thresholds</legend>
              <label>First increase at (%)<input name="stepAt" type="number" min="1" max="98" required [(ngModel)]="stepAt"></label>
              <label>First price (₹)<input name="stepPrice" type="number" min="1" max="10000000" step="1" required [(ngModel)]="stepPrice"></label>
              <label>Ceiling at (%)<input name="capAt" type="number" min="2" max="99" required [(ngModel)]="capAt"></label>
              <label>Maximum price (₹)<input name="capPrice" type="number" min="1" max="10000000" step="1" required [(ngModel)]="capPrice"></label>
            </fieldset>
            @if (preview(d); as preview) {
              <p>Inventory price after saving <strong>{{money(preview)}}</strong> before discounts.</p>
            }
            <div class="tools">
              <button type="submit" [disabled]="busy() || form.invalid">Save pricing</button>
              @if (d.rule) { <button type="button" [disabled]="busy()" (click)="refresh(null)">Disable pricing</button> }
            </div>
          </form>
        }
        <details>
          <summary>Revenue by ticket price</summary>
          <p>Confirmed paid orders after discounts, before any separate partial refund deductions.</p>
          @for (s of d.sales; track s.unitMinor) {
            <div class="row"><span>{{s.quantity}} × {{money(s.unitMinor)}}</span><strong>{{money(s.revenueMinor)}}</strong></div>
          } @empty { <p>No paid tickets confirmed yet.</p> }
        </details>
        <details>
          <summary>Inventory price history</summary>
          <p>Latest 30 rule and inventory changes. Prices exclude early-bird and coupon discounts.</p>
          @for (h of d.history; track $index) {
            <div class="row">
              <span>{{h.changedAt | date:'d MMM y, HH:mm'}} · {{h.reason}} · {{h.sold}} / {{h.capacity}}
                @if (h.rule; as r) { <small>{{money(h.baseMinor)}} → {{money(r.stepPrice)}} at {{r.stepAt}}% → {{money(r.capPrice)}} at {{r.capAt}}%</small> }
              </span>
              <strong>{{money(h.priceMinor)}}</strong>
            </div>
          } @empty { <p>No pricing changes yet.</p> }
        </details>
      }
    </section>
  `,
  styles:[`
    section{padding:20px;margin-top:16px;border:1px solid #dcd7e0;border-radius:16px;background:white;color:#231c2b;overflow-wrap:anywhere}
    h2{margin:0;font-size:19px}p,small{display:block;color:#645e6a;font-size:13px;line-height:1.6}
    .stats,fieldset{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(160px,100%),1fr));gap:12px}
    .stats div{padding:14px;background:#f6f3f8;border-radius:12px;font-size:13px}.stats strong{display:block;margin-top:6px;font-size:17px}
    fieldset{padding:14px 0;border:0;min-width:0}label{display:grid;gap:6px;font-size:13px;min-width:0}
    button,select,input{padding:11px;border:1px solid #d2ccd8;border-radius:10px;font:inherit;min-width:0;max-width:100%;box-sizing:border-box;background:white;color:#231c2b}
    button{background:#38233e;color:white;cursor:pointer;font-size:13px}button:disabled{opacity:.5}
    .tools,.row{display:flex;flex-wrap:wrap;align-items:end;gap:10px}.row{justify-content:space-between;font-size:13px;padding:10px 0}
    details{margin-top:16px;border-top:1px solid #e4e0e6;padding-top:14px}summary{cursor:pointer;font-weight:600}
  `]
})
export class DemandPanelComponent implements OnChanges,OnDestroy {
  @Input({required:true}) event!:AdminEventView;
  @Input() locked=false;
  section='';
  stepAt=50;capAt=80;
  stepPrice:number|null=null;
  capPrice:number|null=null;
  money=rupees;
  data=signal<DemandDashboard|null>(null);
  notice=signal('');
  busy=signal(false);
  private api=inject(ApiService);
  private pending?:Subscription;

  ngOnChanges(changes:SimpleChanges) {
    if (changes['event']) this.select(this.event.ticketTypes.find(t=>t.id===this.section)?.id || this.event.ticketTypes[0].id);
  }
  ngOnDestroy(){this.pending?.unsubscribe();}
  select(id:string) {
    this.section=id;
    this.data.set(null);
    this.refresh();
  }
  refresh(rule?:DemandRule|null) {
    const old=this.data();
    if (rule!==undefined && (this.busy() || !old || this.locked)) return;
    this.pending?.unsubscribe();
    this.busy.set(true);
    this.notice.set('Updating prices…');
    const {id}=this.event;
    const section=this.section;
    let saved=false;
    const write=rule===undefined ? of<void>(undefined) : this.api.saveDemandPricing(id,section,old!,rule);
    this.pending=write.pipe(switchMap(()=>{
      saved=rule!==undefined;
      return this.api.demandPricing(id,section);
    })).subscribe({
      next:d=>{
        this.data.set(d);
        this.stepAt=d.rule?.stepAt??50;
        this.capAt=d.rule?.capAt??80;
        this.stepPrice=d.rule?d.rule.stepPrice/100:null;
        this.capPrice=d.rule?d.rule.capPrice/100:null;
        this.notice.set(saved?'Pricing saved.':'');
        this.busy.set(false);
      },
      error:err=>{
        this.busy.set(false);
        if (saved) this.data.set(null);
        this.notice.set(saved?'Saved. Refresh to see the latest prices.':err.error?.message || 'Unable to update prices. Refresh and retry.');
      }
    });
  }
  private draft() {
    return {stepAt:this.stepAt,capAt:this.capAt,stepPrice:Number(this.stepPrice)*100,capPrice:Number(this.capPrice)*100};
  }
  preview(d:DemandDashboard) {
    const rule=this.draft();
    if (!validDemandRule(d.baseMinor,rule)) return null;
    return d.sold*100>=rule.capAt*d.capacity?rule.capPrice:d.sold*100>=rule.stepAt*d.capacity?rule.stepPrice:d.baseMinor;
  }
  apply(d:DemandDashboard) {
    if (!this.preview(d) || !Number.isInteger(this.stepPrice) || !Number.isInteger(this.capPrice)) {
      this.notice.set('Enter increasing whole percentages from 1 to 99 and two increasing whole-rupee prices above regular, up to ₹1 crore.');
      return;
    }
    this.refresh(this.draft());
  }
}
