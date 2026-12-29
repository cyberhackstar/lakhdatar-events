import { Component, inject, input } from '@angular/core';
import { ApiService } from '../core/api/api.service';

@Component({
  selector: 'lk-ticket-alert',
  standalone: true,
  template: `
    <details>
      <summary>Notify me when tickets return</summary>
      @if (!sent) {
        <p>Confirm by email for one alert for {{ name() }}. Joining the waitlist does not reserve tickets.</p>
        <form (submit)="$event.preventDefault(); join(email.value)">
          <input #email type="email" placeholder="Your email" autocomplete="email" [attr.aria-label]="'Email for ' + name()" required maxlength="254" />
          <button type="submit" [disabled]="busy">{{busy ? 'Joining…' : 'Join waitlist'}}</button>
        </form>
      }
      <p role="status">{{message}}</p>
    </details>
  `,
  styles: [`
    details{border-top:1px solid var(--line);padding-top:10px;font-size:14px;line-height:1.45}
    summary{cursor:pointer;font-weight:600;color:#f6d89b}
    form{display:flex;gap:8px;flex-wrap:wrap}input,button{border-radius:9px;min-height:44px;padding:8px 10px;border:1px solid #907651}
    input{font-size:16px;flex:1 1 160px;min-width:0;background:#15111d;color:white}
    button{background:#f6d89b;color:#23182b;cursor:pointer;font-weight:bold;flex:auto}p:empty{margin:0}
  `]
})
export class TicketAlertComponent {
  readonly type = input.required<string>();
  readonly name = input.required<string>();
  private readonly api = inject(ApiService);
  busy = false;
  sent = false;
  message = '';

  join(email: string) {
    if (this.busy || this.sent) return;
    this.busy = true;
    this.message = '';
    this.api.joinAlert(this.type(), email.trim()).subscribe({
      next: () => {
        this.sent = true;
        this.busy = false;
        this.message = 'Check your inbox. New signups need confirmation within 24 hours. Already joined? Your original link still works.';
      },
      error: err => {
        this.busy = false;
        this.message = err.error?.message || 'Could not join the waitlist. Try again later.';
      }
    });
  }
}
