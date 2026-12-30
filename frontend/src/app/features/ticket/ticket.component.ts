import { CommonModule } from '@angular/common';
import { Component, OnInit, inject } from '@angular/core';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { ApiService } from '../../core/api/api.service';
import { TicketView } from '../../core/api/api.models';
import { CoBrandedHeaderComponent } from '../../core/branding/co-branded-header.component';

@Component({
  selector: 'lk-ticket',
  standalone: true,
  imports: [CommonModule, RouterLink, CoBrandedHeaderComponent],
  template: `
    <div class="ticket-page" *ngIf="ticket as t; else status">
      <lk-co-branded-header *ngIf="(t.brand.technologyPartnerEnabled && t.brand.technologyPartnerLogoUrl) ||
        (t.brand.brandingMode !== 'TEXT_ONLY' && (t.brand.eventLogoUrl || t.brand.organizerLogoUrl))"
        [brand]="t.brand"></lk-co-branded-header>
      <main>
        <article aria-labelledby="event">
          <header>
            <div class="line"><b>neela<span>Events</span></b><small>PASS {{ t.ticketPosition }} / {{ t.orderTicketCount }}</small></div>
            <h1 id="event">{{ t.eventName }}</h1>
            <time [attr.datetime]="t.startsAt">{{ start }}</time>
          </header>
          <div class="stub">
            <section>
              <div class="badge" [class.closed]="t.status !== 'ISSUED'">{{ statusLabel(t.status) }}</div>
              <small>Admission</small><h2>{{ t.ticketType }}</h2>
              <p *ngIf="t.source === 'COMPLIMENTARY_MANAGER'">Complimentary · Manager issued<span *ngIf="t.issuedByName"> by {{t.issuedByName}}</span></p>
              <small>Guest</small><strong>{{ t.attendeeName || 'Guest' }}</strong>
              <small *ngIf="t.brand.organizerName">Organiser</small><strong>{{ t.brand.organizerName }}</strong>
              <small>Venue</small><strong>{{ t.venueName || 'Venue to be announced' }}</strong>
              <p>{{ t.venueAddress }}</p>
              <a *ngIf="directions" [href]="directions" target="_blank" rel="noopener noreferrer">Get directions</a>
              <p *ngIf="checked">Checked in {{ checked }}</p>
              <p *ngIf="end && t.status === 'ISSUED'">Ends {{ end }}</p>
            </section>
            <aside>
              <ng-container *ngIf="t.status === 'ISSUED'">
                <button class="code" (click)="gate.showModal()" aria-label="Enlarge entry QR code">
                  <img [src]="t.qrDataUri" alt="Secure entry QR code" draggable="false"/>
                  Tap to enlarge
                </button>
                <dialog #gate aria-label="Gate pass">
                  <strong>{{ t.ticketType }}</strong>
                  <img [src]="t.qrDataUri" alt="Entry QR code"/>
                  <p>{{ t.ticketNumber }} · {{ t.ticketPosition }} of {{ t.orderTicketCount }}</p>
                  <button (click)="gate.close()" autofocus>Close</button>
                </dialog>
              </ng-container>
              <strong>{{ t.ticketNumber }}</strong>
              <p>{{ t.orderTicketCount }} {{ t.orderTicketCount === 1 ? 'seat' : 'seats' }} booked in this order</p>
            </aside>
          </div>
          <footer *ngIf="t.status === 'ISSUED'">One entry per code. Keep your pass private and save a copy before you travel.</footer>
        </article>
        <div class="ticket-actions" *ngIf="t.status === 'ISSUED'">
          <button (click)="savePdf()">Save as PDF</button>
          <button class="secondary" (click)="share()">Share ticket</button>
        </div>
        <p role="status" *ngIf="feedback">{{ feedback }}</p>
        <details class="transfer" *ngIf="t.transferable">
          <summary>Transfer this ticket</summary>
          <p>The buyer will receive a private email to choose the recipient. When they accept, your QR and saved copies stop working. This ticket can only be transferred once.</p>
          <button type="button" [disabled]="sending || sent" (click)="requestTransfer()">Email the buyer a transfer link</button>
          <p role="status">{{notice}}</p>
        </details>
        <nav><a routerLink="/recover">Recover tickets</a><a routerLink="/">Explore events</a>
          <a *ngIf="t.brand.technologyPartnerEnabled" [href]="t.brand.technologyPartnerUrl" target="_blank" rel="noopener noreferrer">Powered by {{ t.brand.technologyPartnerName }}</a>
        </nav>
      </main>
    </div>
    <ng-template #status><div class="ticket-status"><div class="status-mark">!</div><div class="eyebrow">Secure ticket access</div><h1>{{ error ? 'Ticket unavailable.' : 'Loading your ticket…' }}</h1><p *ngIf="error">This ticket link is invalid, expired, or no longer available. Retrieve it again from your order using the recovery page.</p><a *ngIf="error" routerLink="/recover" class="status-link">Recover my ticket →</a></div></ng-template>
  `,
  styleUrl: './ticket.component.css'
})
export class TicketComponent implements OnInit {
  private readonly route = inject(ActivatedRoute);
  private readonly api = inject(ApiService);
  ticket?: TicketView;
  private accessToken = '';
  error = false;
  loading = true;

  start = '';
  end = '';
  checked = '';
  directions = '';
  feedback = '';

  ngOnInit(): void {
    const id = this.route.snapshot.paramMap.get('ticketId') || '';
    const fragment = this.route.snapshot.fragment || '';
    const printRequested = this.route.snapshot.queryParamMap.get('print') === '1';
    const token = fragment.startsWith('access=') ? this.decodeFragmentToken(fragment.slice(7)) : '';
    this.accessToken = token;
    if (!id || !token || token.length > 512) { this.loading = false; this.error = true; return; }
    // Remove bearer credentials from the visible URL/history after navigation; the fragment is never sent in HTTP logs.
    if (fragment.startsWith('access=')) {
      const clean = `${location.pathname}${printRequested ? '' : location.search}`;
      history.replaceState(history.state, '', clean);
    }
    this.api.ticket(id, token).subscribe({
      next: t => {
        this.ticket = t; this.loading = false; this.error = false;
        const format = new Intl.DateTimeFormat('en-IN', {
          timeZone: t.timezone || 'Asia/Kolkata', weekday: 'short', day: 'numeric',
          month: 'short', year: 'numeric', hour: 'numeric', minute: '2-digit', timeZoneName: 'short'
        });
        this.start = format.format(new Date(t.startsAt));
        if (t.endsAt) this.end = format.format(new Date(t.endsAt));
        if (t.checkedInAt) this.checked = format.format(new Date(t.checkedInAt));
        const place = [t.venueName, t.venueAddress].filter(Boolean).join(', ');
        if (place) this.directions = 'https://www.google.com/maps/search/?api=1&query=' + encodeURIComponent(place);
        document.title = `${t.ticketNumber} · ${t.eventName} · ${t.brand.organizerName || 'neelaEvents'}`;
        if (printRequested && t.status === 'ISSUED') setTimeout(() => this.savePdf(), 350);
      },
      error: () => { this.loading = false; this.error = true; }
    });
  }

  private decodeFragmentToken(value: string): string {
    try { return decodeURIComponent(value).trim(); } catch { return ''; }
  }

  statusLabel(status: string): string {
    switch (status) {
      case 'CHECKED_IN': return 'Checked in';
      case 'CANCELLED': return 'Cancelled';
      case 'REFUNDED': return 'Refunded';
      case 'VOID': return 'Voided';
      case 'ISSUED': return 'Valid for entry';
      default: return 'Entry unavailable';
    }
  }

  notice = '';
  sending = false;
  sent = false;
  requestTransfer() {
    if (!this.ticket?.transferable || this.sending || this.sent) return;
    this.sending = true;
    this.api.requestTransfer(this.ticket.ticketId,this.accessToken).subscribe({
      next: () => {
        this.sending = false;
        this.sent = true;
        this.notice = 'Check the buyer’s inbox. The original ticket works until the recipient accepts.';
      },
      error: err => { this.sending = false; this.notice = err.error?.message || 'Could not start this transfer.'; }
    });
  }

  async share(): Promise<void> {
    if (!this.ticket) return;
    const url = `${location.origin}/ticket/${encodeURIComponent(this.ticket.ticketId)}#access=${encodeURIComponent(this.accessToken)}`;
    try {
      if (navigator.share) await navigator.share({ title: `Ticket ${this.ticket.ticketNumber}`, text: `Your neelaEvents ticket ${this.ticket.ticketNumber}`, url });
      else {
        await navigator.clipboard.writeText(url);
        this.feedback = 'Private ticket link copied. Only share it with the attendee.';
      }
    } catch (error) {
      if (!(error instanceof DOMException && error.name === 'AbortError')) this.feedback = 'Sharing unavailable. Save the PDF instead.';
    }
  }
  savePdf(): void {
    if (!this.ticket || !this.accessToken) return;
    this.api.ticketPdf(this.ticket.ticketId, this.accessToken).subscribe({
      next: blob => {
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a'); a.href = url; a.download = `${this.ticket!.ticketNumber}.pdf`; a.style.display = 'none';
        document.body.appendChild(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(url), 1000);
      },
      error: () => this.printFallback()
    });
  }

  private printFallback(): void {
    if (!this.ticket) return;
    const originalTitle = document.title;
    document.title = `${this.ticket.ticketNumber} · ${this.ticket.eventName}`;
    window.print();
    setTimeout(() => { document.title = originalTitle; }, 1000);
  }
}
