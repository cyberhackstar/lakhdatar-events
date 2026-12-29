import { Injectable, OnDestroy, inject, signal } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { firstValueFrom, timeout } from 'rxjs';
import { API_BASE_URL } from '../../core/api/api.tokens';
import { GateRoster, GateSnapshot, QueuedScan, queue } from './offline-queue';

interface Attendance {
  staff:string; total:number; admitted:number; conflicts:number; gates:{gate:string;accepted:number}[];
}

@Injectable()
export class GateSession implements OnDestroy {
  private http=inject(HttpClient);
  private base=inject(API_BASE_URL)+'/checkin/';
  private context={eventId:'',gate:''};
  private scope='';
  private timer?:ReturnType<typeof setInterval>;
  private clock?:ReturnType<typeof setInterval>;
  private destroyed=false;
  private loading=false;
  private roster?:GateRoster;
  readonly counts=signal<Attendance|null>(null);
  readonly pending=signal(0);
  readonly conflicts=signal<QueuedScan[]>([]);
  readonly seconds=signal(0);
  readonly preparing=signal(false);
  readonly syncing=signal(false);
  readonly notice=signal('');
  readonly disconnected=signal(!navigator.onLine);
  lastReference='';
  lane=1;
  lanes=1;
  get activeLane(){return this.roster?.snapshot.lane;}
  get ready(){return !!this.roster && this.roster.remaining()>0;}
  private post<T>(path:string,body:unknown) {
    return firstValueFrom(this.http.post<T>(this.base+path,body).pipe(timeout(12000)));
  }
  start(eventId:string,gate:string) {
    this.context={eventId,gate};
    void this.refresh();
    this.timer=setInterval(()=>{if (!document.hidden) void this.refresh();},15000);
    this.clock=setInterval(()=>this.seconds.set(Math.ceil((this.roster?.remaining()||0)/1000)),1000);
  }
  ngOnDestroy(){
    this.destroyed=true;
    clearInterval(this.timer);
    clearInterval(this.clock);
    this.roster=undefined;
  }
  private async list() {
    const items=await queue.list(this.scope);
    this.pending.set(items.filter(i=>!i.conflict).length);
    this.conflicts.set(items.filter(i=>!!i.conflict));
    return items;
  }
  private fail(err:any) {
    if (err?.status===401 || err?.status===403) {
      this.roster=undefined;
      this.counts.set(null);
      this.notice.set('Sign in with the assigned account to continue. Queued scans are retained.');
    } else if (err?.status===0 || err?.name==='TimeoutError') {
      this.disconnected.set(true);
      this.notice.set('Server unavailable. Waiting to reconnect.');
    } else this.notice.set(err?.error?.message || 'Could not update the scanner. Check storage or retry.');
  }
  async refresh() {
    if (this.loading || this.destroyed || !navigator.onLine || this.preparing()) return;
    this.loading=true;
    try {
      const counts=await this.post<Attendance>('attendance',this.context);
      if (this.destroyed) return;
      const scope=[counts.staff,this.context.eventId,this.context.gate].join(':');
      if (this.scope && this.scope!==scope) this.roster=undefined;
      this.scope=scope;
      this.counts.set(counts);
      this.disconnected.set(!navigator.onLine);
      this.notice.set('');
      const items=await this.list();
      if (!this.pending()) return;
      this.syncing.set(true);
      for (const item of items) {
        if (this.destroyed || !navigator.onLine) break;
        if (item.conflict) continue;
        const {lease,scanId,ticketId,proof,elapsedMs}=item;
        const response=await this.post<{result:string}>('sync',{lease,scanId,ticketId,proof,elapsedMs});
        if (response.result==='ACCEPTED') await queue.remove(item.key);
        else await queue.conflict(item,response.result);
        this.pending.update(n=>Math.max(0,n-1));
      }
      await this.list();
      if (!this.destroyed && navigator.onLine) this.counts.set(await this.post<Attendance>('attendance',this.context));
    } catch(err){this.fail(err);}
    finally {this.loading=false;this.syncing.set(false);}
  }
  async acknowledge(item:QueuedScan) {
    if (!item.conflict || this.syncing()) return;
    try {await queue.remove(item.key);await this.list();} catch(err){this.fail(err);}
  }
  async prepare() {
    if (!this.counts() || this.preparing() || this.syncing() || this.pending() || this.disconnected()) return;
    this.preparing.set(true);
    const previous=this.roster?.snapshot.lease;
    this.roster=undefined;
    try {
      if ((await this.list()).some(i=>!i.conflict)) return;
      const start=performance.now();
      const snapshot=await this.post<GateSnapshot>('prepare',{...this.context,lane:this.lane,lanes:this.lanes,previous});
      if (this.destroyed) return;
      this.roster=new GateRoster(snapshot,performance.now()-start);
      this.seconds.set(Math.ceil(this.roster.remaining()/1000));
      this.notice.set('Offline lane '+snapshot.lane+' ready. Keep this page open.');
    } catch(err){this.fail(err);}
    finally {this.preparing.set(false);}
  }
  revoke() {
    this.roster=undefined;
    this.seconds.set(0);
    this.counts.set(null);
  }
  async forget(token:string) {
    try { await this.roster?.forget(token); }
    catch { this.revoke(); }
  }
  async admit(token:string):Promise<string|null> {
    const active=this.roster;
    if (!active || !this.scope) return 'No offline list. Verify online.';
    try {
      const item=await active.verify(token,this.scope);
      if (typeof item==='string') return item;
      if (active!==this.roster || !this.ready || !this.disconnected()) return 'Connection changed. Scan again.';
      await queue.add(item);
      this.lastReference=item.scanId.slice(0,8);
      this.pending.update(n=>n+1);
      await active.forget(token);
      return null;
    } catch { return 'Duplicate scan or local storage unavailable. Do not admit.'; }
  }
}
