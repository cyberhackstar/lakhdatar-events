import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Subscription } from 'rxjs';
import { Component, DestroyRef, inject } from '@angular/core';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { ApiService } from '../../core/api/api.service';

@Component({
  standalone: true,
  imports: [RouterLink],
  template: `
    @for (link of [token]; track link) {
    <main>
      <a routerLink="/">neelaEvents</a>
      @if (!token) {
        <h1>Ticket transfer</h1>
        <p>Open the private link in your transfer email.</p>
      } @else if (buyer) {
        <h1>Transfer a ticket</h1>
        <p>Check the recipient’s email address carefully. Once accepted, your QR stops working and you cannot undo the transfer. Payment and refunds stay with the original buyer.</p>
        @if (!done) {
          @if (!invited) {
            <form (submit)="$event.preventDefault(); invite(email.value)">
              <label>Recipient email<input #email type="email" autocomplete="off" required maxlength="254" placeholder="guest@example.com" /></label>
              <button [disabled]="busy">Send invitation</button>
            </form>
          }
          <button class="secondary" [disabled]="busy" (click)="cancel()">Cancel pending transfer</button>
        }
      } @else {
        <h1>Accept your ticket</h1>
        <p>Enter your name to accept. This replaces the original QR. Keep your invitation email to reopen your pass. Reopening won’t change the name.</p>
        <form (submit)="$event.preventDefault(); accept(name.value)">
          <label>Attendee name<input #name required autocomplete="name" maxlength="100" /></label>
          <button [disabled]="busy">Accept or open ticket</button>
        </form>
      }
      <p role="status">{{notice}}</p>
    </main>
    }
  `,
  styles: [`
    main{max-width:510px;margin:10vh auto;padding:26px;border-radius:20px;background:#201722;color:#f7f0ec;line-height:1.5}
    a{color:#f7d18b}input,button{display:block;width:100%;box-sizing:border-box;padding:14px;margin-top:12px;border-radius:12px;border:1px solid #f7d18b;font-size:16px}
    button{background:#f7d18b;color:#241520;cursor:pointer;font-weight:bold}.secondary{background:none;color:white}
    input{background:white;color:#251c20}
  `]
})
export class TransferComponent {
  private readonly api = inject(ApiService);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  token = '';
  buyer = false;
  busy = false;
  done = false;
  invited = false;
  notice = '';

  private pending?: Subscription;

  constructor() {
    inject(DestroyRef).onDestroy(() => this.pending?.unsubscribe());
    this.route.fragment.pipe(takeUntilDestroyed()).subscribe(fragment => {
      this.pending?.unsubscribe();
      this.busy = this.invited = this.done = false;
      this.notice = '';
      const match = /^(buyer|guest)=([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$/i.exec(fragment ?? '');
      this.buyer = match?.[1].toLowerCase() === 'buyer';
      this.token = match?.[2] ?? '';
      if (fragment) history.replaceState(history.state,'',location.pathname);
    });
  }

  invite(email: string) {
    if (this.busy || this.invited) return;
    this.busy = true;
    this.pending = this.api.inviteRecipient(this.token,email.trim()).subscribe({
      next: () => {
        this.busy = false;
        this.invited = true;
        this.notice = 'Invitation sent. Keep your buyer email to cancel before acceptance.';
      },
      error: err => this.fail(err)
    });
  }

  cancel() {
    if (this.busy) return;
    this.busy = true;
    this.pending = this.api.cancelTransfer(this.token).subscribe({
      next: () => { this.busy = false; this.done = true; this.notice = 'Transfer cancelled. Your original ticket still works.'; },
      error: err => this.fail(err)
    });
  }

  accept(name: string) {
    if (this.busy) return;
    if (!name.trim()) { this.notice = 'Enter your name.'; return; }
    this.busy = true;
    this.pending = this.api.acceptTransfer(this.token,name.trim()).subscribe({
      next: pass => this.router.navigate(['/ticket',pass.ticketId],{fragment:'access='+pass.accessToken,replaceUrl:true}),
      error: err => this.fail(err)
    });
  }

  private fail(err: {error?: {message?: string}}) {
    this.busy = false;
    this.notice = err.error?.message || 'Unable to update the transfer. Try again later.';
  }
}
