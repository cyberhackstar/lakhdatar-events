import { Component, input } from '@angular/core';
import { AbstractControl, FormArray } from '@angular/forms';

@Component({
  selector: 'lk-venue-designer',
  standalone: true,
  template: `
    @if (sections(); as zones) {
      @if (zones.length) {
        <section aria-label="Venue layout">
          <h3>Venue layout</h3>
          <p>Drag sections or use the arrows to arrange them from front to back. This order is fixed when you create the event. Standing areas stay separate.</p>
          <div class="stage">STAGE</div>
          @for (zone of zones; track zone; let i = $index) {
            <div class="zone" draggable="true" (dragstart)="start($event, zone)" (dragend)="dragged = null"
              (dragover)="allow($event)" (drop)="drop($event, zone)">
              <span aria-hidden="true">⠿</span>
              <div class="info"><strong>{{ i + 1 }} · {{ zone.value.name || 'Unnamed section' }}</strong>
                <small>{{ zone.value.totalQuantity || 0 }} seats · ₹{{ zone.value.priceRupees || 0 }} each</small>
                @if (rows(zone); as count) {
                  <div class="rows" aria-hidden="true" [style.height.px]="count * 4"></div>
                  <small>{{ count }} {{ count === 1 ? 'row' : 'rows' }} · up to {{ zone.value.seatsPerRow }} per row</small>
                } @else { <small>Check the quantity and row width</small> }
              </div>
              <button type="button" [disabled]="!i" [attr.aria-label]="'Move ' + zone.value.name + ' forward'" (click)="move(zone, zones[i-1])">↑</button>
              <button type="button" [disabled]="i === zones.length - 1" [attr.aria-label]="'Move ' + zone.value.name + ' back'" (click)="move(zone, zones[i+1])">↓</button>
            </div>
          }
          <small role="status">{{ notice }}</small>
        </section>
      }
    }
  `,
  styles: [`
    section{margin:20px auto;max-width:570px;color:#352035}p,small{font-size:13px;line-height:1.5}
    .stage{margin:16px auto 10px;width:75%;text-align:center;background:#381930;color:white;border-radius:60% 60% 6px 6px;padding:10px 0;font-size:11px;letter-spacing:.25em}
    .zone{display:flex;align-items:center;gap:6px;padding:10px 6px;margin:7px 0;background:#f7edf3;border:1px solid #dcc4d2;border-radius:12px;cursor:grab}
    .info{flex:1;min-width:0;overflow-wrap:anywhere}small{display:block}
    .rows{margin:6px 0;background:repeating-linear-gradient(#9c617e 0 2px,transparent 2px 4px)}
    button{cursor:pointer;font-size:18px;border-radius:10px;background:white;color:#591339;border:1px solid #dcc4d2;width:40px;height:44px}
    button:disabled{opacity:.38;cursor:default}
  `]
})
export class VenueDesignerComponent {
  readonly tickets = input.required<FormArray>();
  dragged: AbstractControl | null = null;
  notice = '';

  sections() { return this.tickets().controls.filter(c => c.value.seatsPerRow != null); }

  rows(zone: AbstractControl) {
    const {totalQuantity: qty, seatsPerRow: width} = zone.value;
    return Number.isInteger(qty) && qty > 0 && Number.isInteger(width) && width > 0 &&
      width <= 36 && qty <= 26 * width ? Math.ceil(qty / width) : 0;
  }

  start(event: DragEvent, zone: AbstractControl) {
    this.dragged = zone;
    event.dataTransfer?.setData('text/plain', zone.value.name);
  }

  allow(event: DragEvent) { if (this.dragged) event.preventDefault(); }

  drop(event: DragEvent, target: AbstractControl) {
    event.preventDefault();
    if (this.dragged) this.move(this.dragged, target);
    this.dragged = null;
  }

  move(source: AbstractControl, target: AbstractControl) {
    const list = this.tickets();
    const from = list.controls.indexOf(source), to = list.controls.indexOf(target);
    if (from < 0 || to < 0 || from === to) return;
    list.removeAt(from, {emitEvent:false});
    list.insert(to, source);
    list.markAsDirty();
    this.notice = source.value.name + ' moved to position ' + (this.sections().indexOf(source) + 1);
  }
}
