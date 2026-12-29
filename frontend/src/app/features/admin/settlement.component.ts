import { CommonModule } from '@angular/common';
import { Component, inject, Input, OnChanges, OnDestroy, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Observable, Subscription } from 'rxjs';
import { Settlement, SettlementReport } from '../../core/api/api.models';
import { ApiService } from '../../core/api/api.service';
import { ADMIN_UI_STYLES } from './admin.styles';
import { settlementCsv } from './settlement-export';

@Component({
  selector:'lk-settlements', standalone:true, imports:[CommonModule,FormsModule],
  template:`
    <section class="card">
      <div class="section-head">
        <div><h2>Organizer settlements</h2>
          <p>Commission applies to captured sales after completed refunds. Amounts exclude any separate bank fees or tax adjustments.</p>
        </div>
        <button class="a-btn sm" [disabled]="!filtered.length || busy()" (click)="download()">Export CSV</button>
      </div>
      <div class="filters">
        <input type="search" aria-label="Search settlements" placeholder="Event or organizer" [(ngModel)]="query" (ngModelChange)="filter()" />
        <select aria-label="Settlement status" [(ngModel)]="status" (ngModelChange)="filter()">
          <option value="">All settlements</option>
          @for (label of labels | keyvalue; track label.key) { <option [value]="label.key">{{label.value}}</option> }
        </select>
      </div>
      <p role="status">{{notice()}}</p>
      @for (r of filtered.slice(page*8,page*8+8); track r.eventId) {
        <article>
          <div class="heading"><div><small>{{r.organizer}} · {{r.eventStatus}}</small><h3>{{r.event}}</h3></div>
            <span [class.ok]="r.status==='PAID' || r.status==='READY'">{{labels[r.status]}}</span>
          </div>
          <dl>
            @for (m of metrics; track m.key) {
              <div><dt>{{m.label}}</dt><dd>{{money(r[m.key],r.currency)}}</dd></div>
            }
          </dl>
          @if (r.rateBps!=null) { <p>Commission rate {{r.rateBps/100 | number:'1.2-2'}}%</p> }
          @if (r.pending || r.discrepancies) {
            <p>{{r.pending}} pending payments or refunds · {{r.discrepancies}} payment discrepancies. Check the ledger before settlement.</p>
          }
          @if (r.status==='ADJUSTMENT') { <p>The payable amount changed after payout. Reconcile the balance manually.</p> }
          @if (r.reference) { <p>Transfer {{r.reference}} · Recorded {{r.recordedAt | date:'medium'}}</p> }
          @if (report()?.canManage && !r.paidMinor) {
            @if (editing!==r.eventId) {
              <div class="filters">
                <button class="a-btn sm" [disabled]="busy()" (click)="edit(r,false)">Set commission</button>
                @if (r.status==='READY') {
                  <button class="a-btn sm" [disabled]="busy()" (click)="edit(r,true)">Record payout</button>
                }
              </div>
            } @else {
              <form #form="ngForm" (ngSubmit)="save(r)">
                @if (payout) {
                  <p>Only record a completed external transfer. This action cannot be undone and sends no money.</p>
                  <label>Transfer reference<input name="reference" required pattern="[a-zA-Z0-9][a-zA-Z0-9_\\/\\-]{5,79}" [(ngModel)]="reference" maxlength="80" /></label>
                  <label><input name="confirm" type="checkbox" required [(ngModel)]="confirmed" />
                    I verified the transfer of {{money(r.payableMinor,r.currency)}} to {{r.organizer}} for {{r.event}}.
                  </label>
                } @else {
                  <label>Agreed commission (%)<input type="number" min="0" max="100" step="0.01" required name="rate" [(ngModel)]="rate" /></label>
                }
                <div class="filters">
                  <button class="a-btn sm" type="submit" [disabled]="form.invalid || busy()">{{payout?'Confirm record':'Save rate'}}</button>
                  <button class="a-btn sm" type="button" [disabled]="busy()" (click)="editing=''">Cancel</button>
                </div>
              </form>
            }
          }
        </article>
      } @empty {
        @if (!busy() && report()) { <p>No matching events.</p> }
      }
      @if (filtered.length>8) {
        <div class="pager"><button class="a-btn sm" [disabled]="!page" (click)="page=page-1">Previous</button>
          {{page*8+1}}–{{page*8+filtered.slice(page*8,page*8+8).length}} of {{filtered.length}}
          <button class="a-btn sm" [disabled]="(page+1)*8>=filtered.length" (click)="page=page+1">Next</button>
        </div>
      }
    </section>
  `,
  styles:[ADMIN_UI_STYLES,`
    article{padding:18px 0;border-top:1px solid var(--line);overflow-wrap:anywhere}
    .heading,.filters{display:flex;align-items:center;gap:12px;flex-wrap:wrap}.heading{justify-content:space-between}
    h3{margin:4px 0;font-size:17px}span{color:#804515;background:#fff0d2;border-radius:16px;padding:6px 12px;font-size:12px}
    .ok{color:#155638;background:#d9f3e5}small,dt,p,label{font-size:13px;color:#635e6d}
    dl{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(115px,100%),1fr));gap:14px}
    dd{margin:6px 0 0;font-weight:700;font-variant-numeric:tabular-nums}
    input:not([type=checkbox]),select{padding:10px;border:1px solid #cbc7cd;background:white;color:#241e28;border-radius:9px;max-width:100%;min-width:0}
    form{display:grid;gap:14px;padding:14px;background:#f8f6fa;border-radius:12px}label input:not([type=checkbox]){display:block;margin-top:6px}
    .section-head{flex-wrap:wrap}.card{margin-bottom:18px}
  `]
})
export class SettlementComponent implements OnChanges,OnDestroy {
  @Input() version=0;
  private api=inject(ApiService);
  private request?:Subscription;
  report=signal<SettlementReport|null>(null);
  busy=signal(false);
  notice=signal('');
  labels={READY:'Ready',PENDING:'Pending',REVIEW:'Review ledger',ADJUSTMENT:'Adjustment due',
    PAID:'Paid',NO_DUE:'Nothing due',RATE_REQUIRED:'Rate required'};
  metrics=[{key:'grossMinor',label:'Gross'},{key:'refundsMinor',label:'Refunds'},{key:'netMinor',label:'Net'},
    {key:'commissionMinor',label:'Commission'},{key:'payableMinor',label:'Payable'},
    {key:'paidMinor',label:'Paid'},{key:'balanceMinor',label:'Balance'}] as const;
  filtered:Settlement[]=[];
  page=0; query=''; status=''; editing=''; payout=false; reference=''; confirmed=false; rate:number|null=null;
  ngOnChanges(){ if (!this.busy()) this.load(); }
  ngOnDestroy(){this.request?.unsubscribe();}
  money(n:number|null,currency:string){
    return n==null?'—':new Intl.NumberFormat('en-IN',{style:'currency',currency}).format(n/100);
  }
  filter(){
    this.page=0;this.editing='';
    const q=this.query.trim().toLowerCase();
    this.filtered=(this.report()?.items||[]).filter(r=>(!this.status || r.status===this.status)
      && (r.event+' '+r.organizer).toLowerCase().includes(q));
  }
  load(message=''){
    this.busy.set(true);this.notice.set('Refreshing settlements…');
    this.request=this.api.settlements().subscribe({
      next:data=>{this.report.set(data);this.filter();this.notice.set(message);this.busy.set(false);},
      error:()=>{this.report.set(null);this.filter();this.notice.set(message+' Could not load settlements. Refresh to retry.');this.busy.set(false);}
    });
  }
  edit(row:Settlement,payout:boolean){
    this.editing=row.eventId;this.payout=payout;this.reference='';this.confirmed=false;
    this.rate=row.rateBps==null?null:row.rateBps/100;
    this.notice.set('');
  }
  save(row:Settlement){
    if (this.busy() || this.editing!==row.eventId) return;
    let action:Observable<void>;
    if (this.payout) {
      if (!this.confirmed || row.status!=='READY') return;
      action=this.api.recordPayout(row,this.reference);
    } else {
      if (this.rate==null || Math.round(this.rate*100)/100!==this.rate) {
        this.notice.set('Enter a percentage with at most two decimal places.'); return;
      }
      action=this.api.setCommission(row,Math.round(this.rate*100));
    }
    this.busy.set(true);
    this.request=action.subscribe({
      next:()=>this.load(this.payout?'External payout recorded.':'Commission saved.'),
      error:err=>this.load(err.error?.message || 'Could not verify the change. Check the refreshed record before retrying.')
    });
  }
  download(){
    const a=document.createElement('a');
    a.href=URL.createObjectURL(new Blob([settlementCsv(this.filtered)],{type:'text/csv;charset=utf-8'}));
    a.download='neelaEvents-settlements.csv';
    a.click();
    setTimeout(()=>URL.revokeObjectURL(a.href),1000);
  }
}
