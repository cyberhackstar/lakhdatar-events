import { Component, computed, inject, input, output, signal } from '@angular/core';
import { ApiService } from '../core/api/api.service';
import { TicketTypeView } from '../core/api/api.models';
import { rupees } from '../core/format';

export function seatRows(count: number, width: number): string[][] {
  if (!Number.isInteger(width) || width < 1 || width > 36 ||
      !Number.isInteger(count) || count < 1 || count > 26 * width) return [];
  return Array.from({length: Math.ceil(count / width)}, (_, row) =>
    Array.from({length: Math.min(width, count - row * width)}, (_, col) =>
      String.fromCharCode(65 + row) + (col + 1)));
}

@Component({
  standalone: true, selector: 'lk-seat-map',
  template: `
    <button class="chip" type="button" (click)="open(map)" aria-haspopup="dialog">
      {{ selected().length ? 'Change seats' : 'Choose seats' }}
    </button>
    @if (selected().length) { <p>{{ selected().join(' · ') }}</p> }
    <dialog #map (close)="visible.set(false)" [attr.aria-label]="tier().name + ' seat map'">
      @if (visible()) {
        <header>
          <div><small>Choose seats</small><h3>{{ tier().name }}</h3></div>
          <button type="button" class="chip" (click)="map.close()" aria-label="Close seat map">Close</button>
        </header>
        <div class="legend"><span>Available</span><span>Selected</span><span>Unavailable</span></div>
        @if (loading()) { <p role="status">Checking availability…</p> }
        @else if (failed()) { <p role="alert">Could not check seats. Refresh to try again.</p> }
        @else {
          <div class="stage">STAGE</div>
          @if ((tier().seatsPerRow || 0) > 5) { <small>Scroll sideways to see any seats off screen</small> }
          <div class="scroll" tabindex="0" role="group" aria-label="Seat rows, scroll to see more">
            <div class="plan">
              @for (row of rows(); track $index) {
                <div class="row">
                  @for (seat of row; track seat) {
                    <button type="button" class="seat" [attr.aria-label]="'Seat ' + seat"
                      [attr.aria-pressed]="draft().includes(seat)" [disabled]="occupied().has(seat)"
                      [attr.aria-disabled]="!draft().includes(seat) && draft().length >= tier().maxPerOrder"
                      (click)="toggle(seat)">{{ seat }}</button>
                  }
                </div>
              }
            </div>
          </div>
        }
        <p aria-live="polite">{{ notice() }} {{ draft().join(', ') || 'No seats selected' }}</p>
        <small>Choose {{ tier().minPerOrder }}–{{ tier().maxPerOrder }} seats. Seats are held once payment checkout starts.</small>
        <footer>
          <button type="button" class="chip" [disabled]="loading()" (click)="refresh()">Refresh</button>
          <button type="button" class="btn btn-primary" (click)="apply(map)"
            [disabled]="failed() || loading() || (draft().length > 0 && draft().length < tier().minPerOrder)">
            {{ draft().length ? 'Use seats · ' + total() : 'Clear selection' }}
          </button>
        </footer>
      }
    </dialog>
  `,
  styles: [`
    :host{display:block;min-width:0}button{font-family:inherit;cursor:pointer;min-height:44px}
    dialog{width:min(94vw,900px);max-height:92dvh;border:1px solid #554631;border-radius:22px;background:#141219;color:#faf7f1;padding:clamp(14px,3vw,28px)}
    dialog::backdrop{background:#05040ace}header,footer,.legend{display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap}
    h3,p{margin:6px 0 10px;overflow-wrap:anywhere}h3{font-size:24px}small{color:#c1b9cb;line-height:1.5}
    .legend{justify-content:center;margin:14px 0;font-size:12px;gap:10px}
    .legend span:before{content:"";display:inline-block;border:1px solid #bca97d;width:10px;height:10px;border-radius:3px;margin-right:5px}
    .legend span:nth-child(2):before,.seat[aria-pressed=true]{background:#f3cc85;color:#1a1210}
    .legend span:last-child:before,.seat:disabled{background:#3a3643;color:#aaa4b0;border-color:transparent;cursor:default}
    .stage{border-top:3px solid #f3cc85;border-radius:50%;width:75%;margin:22px auto 12px;text-align:center;padding-top:8px;font-size:11px;letter-spacing:.3em;color:#f3cc85}
    .scroll{overflow:auto;max-height:42dvh;overscroll-behavior:contain;padding:4px}.plan{width:max-content;margin:auto}
    .row{display:flex;gap:5px;margin-bottom:6px}.seat{width:44px;min-height:44px;border:1px solid #bca97d;border-radius:9px 9px 5px 5px;background:transparent;color:inherit;font-size:13px;padding:0}
    .seat:focus-visible,.seat:enabled:hover{outline:2px solid #fff;outline-offset:1px}
    footer{margin-top:16px}.btn{padding-inline:14px;font-size:14px}p{font-size:14px;color:var(--gold-2)}
  `]
})
export class SeatMapComponent {
  private readonly api = inject(ApiService);
  readonly tier = input.required<TicketTypeView>();
  readonly selected = input.required<string[]>();
  readonly selection = output<string[]>();
  readonly rows = computed(() => seatRows(this.tier().seatCount || 0, this.tier().seatsPerRow || 0));
  readonly draft = signal<string[]>([]);
  readonly occupied = signal(new Set<string>());
  readonly visible = signal(false);
  readonly loading = signal(false);
  readonly failed = signal(false);
  readonly notice = signal('');
  readonly total = computed(() => rupees(this.tier().priceMinorUnits * this.draft().length, this.tier().currency));
  private request = 0;

  open(dialog: HTMLDialogElement) {
    this.visible.set(true);
    this.draft.set([...this.selected()]);
    dialog.showModal();
    this.refresh();
  }

  refresh() {
    const request = ++this.request;
    this.loading.set(true);
    this.failed.set(false);
    this.notice.set('');
    this.api.occupiedSeats(this.tier().id).subscribe({
      next: labels => {
        if (request !== this.request) return;
        this.occupied.set(new Set(labels));
        const valid = this.draft().filter(label => !this.occupied().has(label));
        if (valid.length !== this.draft().length) this.notice.set('Unavailable seats removed. Review before continuing.');
        this.draft.set(valid);
        this.loading.set(false);
      },
      error: () => {
        if (request !== this.request) return;
        this.failed.set(true);
        this.loading.set(false);
      }
    });
  }

  toggle(seat: string) {
    const seats = this.draft();
    if (this.occupied().has(seat)) return;
    this.notice.set('');
    if (seats.includes(seat)) this.draft.set(seats.filter(s => s !== seat));
    else if (seats.length < this.tier().maxPerOrder) this.draft.set([...seats, seat]);
    else this.notice.set('Maximum reached.');
  }

  apply(dialog: HTMLDialogElement) {
    this.selection.emit(this.draft());
    dialog.close();
  }
}
