import { ChangeDetectorRef, Component, inject, Input, OnChanges, OnDestroy, SimpleChanges } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Observable, of, Subscription, switchMap } from 'rxjs';
import { Artist, ArtistOption } from '../../core/api/api.models';
import { ApiService } from '../../core/api/api.service';

@Component({
  selector:'lk-artist-panel', standalone:true, imports:[FormsModule],
  template:`
    <section>
      <h2>Artist lineup</h2>
      <p>Reuse profiles across your events. Adding an artist to a published show emails their confirmed followers.</p>
      @for (item of options; track item.artist.id) {
        <div>
          <span><strong>{{item.artist.name}}</strong> · {{item.artist.genre}} · {{item.followers}} followers
            @if (item.selected) { <b>On lineup</b> }
          </span>
          @if (!locked) {
            <button [disabled]="busy || !!draft" (click)="edit(item.artist)">Edit profile</button>
            <button [disabled]="busy || !!draft" (click)="toggle(item)">{{item.selected?'Remove from lineup':'Add to lineup'}}</button>
          }
        </div>
      }
      @if (!locked) {
        @if (draft; as a) {
          <form #form="ngForm" (ngSubmit)="save(a)">
            <label>Artist name<input name="name" [(ngModel)]="a.name" required maxlength="120" [readonly]="!!a.id"></label>
            <label>Genre<input name="genre" [(ngModel)]="a.genre" required maxlength="80"></label>
            <label>Bio<textarea name="bio" [(ngModel)]="a.bio" required maxlength="1200"></textarea></label>
            <label>HTTPS photo URL (optional)<input name="photo" type="url" [(ngModel)]="a.photoUrl" maxlength="1000"></label>
            <button [disabled]="busy || form.invalid">{{a.id?'Save across all events':'Create and add to lineup'}}</button>
            <button type="button" [disabled]="busy" (click)="draft=null">Cancel</button>
          </form>
        } @else {
          <button [disabled]="busy" (click)="edit()">New artist</button>
        }
      }
      <p role="status">{{notice}}</p>
    </section>
  `,
  styles:[`
    section{margin-top:16px;padding:20px;border:1px solid #8885;border-radius:16px;overflow-wrap:anywhere}
    h2{margin:0}div,form{display:flex;align-items:center;flex-wrap:wrap;gap:10px;padding:14px 0;border-top:1px solid #8884}
    span{flex:1 1 220px}b{display:inline-block;color:#196341;background:#cef5db;padding:3px 8px;border-radius:8px}
    label{width:100%}input,textarea,button{padding:10px;border:1px solid #8888;border-radius:9px;font:inherit}
    input,textarea{display:block;width:100%;box-sizing:border-box;background:transparent;color:inherit}
    button{background:#35213e;color:white;cursor:pointer}button:disabled{opacity:.55}
  `]
})
export class ArtistPanelComponent implements OnChanges, OnDestroy {
  @Input({required:true}) eventId = '';
  @Input() locked = false;
  options: ArtistOption[] = [];
  draft: Artist|null = null;
  busy = false;
  notice = '';
  private api = inject(ApiService);
  private readonly view = inject(ChangeDetectorRef);
  private pending?: Subscription;

  ngOnChanges(changes:SimpleChanges) {
    if (changes['eventId']) {
      this.pending?.unsubscribe();
      this.draft=null;
      this.options=[];
      this.load();
    }
  }
  ngOnDestroy() { this.pending?.unsubscribe(); }
  edit(a?:Artist) {
    this.draft=a ? {...a} : {id:'',name:'',genre:'',bio:'',photoUrl:''};
    this.notice='';
  }
  save(a:Artist) { this.write(this.api.saveArtist(this.eventId,a)); }
  toggle(item:ArtistOption) { this.write(this.api.changeLineup(this.eventId,item.artist.id,!item.selected)); }

  private write(request:Observable<unknown>) {
    if (!this.locked && !this.busy) this.load(request);
  }

  private load(write?:Observable<unknown>) {
    this.busy=true;
    this.notice=write ? 'Saving…' : 'Loading lineup…';
    let saved=false;
    this.pending=(write ?? of(null)).pipe(
      switchMap(()=>{
        saved=!!write;
        this.draft=null;
        return this.api.artistOptions(this.eventId);
      })
    ).subscribe({
      next:items=>{
        this.options=items;
        this.busy=false;
        this.notice=saved ? 'Saved.' : '';
        this.view.markForCheck();
      },
      error:err=>{
        this.busy=false;
        this.notice=write && !saved ? err.error?.message || 'Could not save artist.'
          : (saved ? 'Saved. ' : '')+'Could not refresh artists. Reload this page.';
        this.view.markForCheck();
      }
    });
  }
}
