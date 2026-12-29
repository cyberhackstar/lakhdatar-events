import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Subscription } from 'rxjs';
import { Component, DestroyRef, inject, signal } from '@angular/core';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { ApiService } from '../../core/api/api.service';

@Component({
  standalone: true,
  imports: [RouterLink],
  template: `
    <main>
      <a routerLink="/">neelaEvents</a>
      @if (artist) {
        <h1>Artist alerts</h1>
        <p>Confirm to get an email for each new show from this artist and organizer. You can unsubscribe at any time.</p>
      } @else {
      <h1>Ticket availability alert</h1>
      <p>Confirm to get one email when tickets return. No seats are reserved. Use the same link to cancel at any time.</p>
      }
      @if (token() && !cancelled) {
        <div>
          @if (!confirmed) {
            <button [disabled]="busy" (click)="manage(true)">Confirm alert</button>
          }
          <button class="cancel" [disabled]="busy" (click)="manage(false)">{{ artist ? 'Unsubscribe' : 'Cancel alert' }}</button>
        </div>
      }
      <p role="status">{{message}}</p>
      <a routerLink="/events">Browse events →</a>
    </main>
  `,
  styles: [`
    main{margin:12vh auto;max-width:540px;padding:24px;color:#fcf5eb;background:#19151d;border-radius:20px;line-height:1.55}
    a{color:#f7d18b}div{display:flex;gap:12px;flex-wrap:wrap}
    button{cursor:pointer;background:#f7d18b;color:#23182b;border:1px solid #f7d18b;border-radius:12px;padding:14px 20px;font-weight:bold}
    .cancel{background:transparent;color:white}
  `]
})
export class ManageAlertComponent {
  private readonly api = inject(ApiService);
  private readonly route = inject(ActivatedRoute);
  readonly artist = this.route.snapshot.data['artist'] === true;
  readonly token = signal('');
  busy = false;
  confirmed = false;
  cancelled = false;
  message = '';
  private pending?: Subscription;

  constructor() {
    inject(DestroyRef).onDestroy(() => this.pending?.unsubscribe());
    this.route.fragment.pipe(takeUntilDestroyed()).subscribe(value => {
      this.pending?.unsubscribe();
      this.busy = this.confirmed = this.cancelled = false;
      this.message = '';
      this.token.set('');
      const fragment = value ?? '';
      if (fragment) history.replaceState(history.state,'',location.pathname);
      if (/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(fragment)) this.token.set(fragment);
      else this.message = 'Open the full link in your confirmation email.';
    });
  }

  manage(confirm: boolean) {
    if (this.busy || !this.token()) return;
    this.busy = true;
    this.pending = (this.artist ? this.api.manageFollow(this.token(),confirm) : this.api.manageAlert(this.token(),confirm)).subscribe({
      next: () => {
        this.busy = false;
        this.confirmed = confirm;
        this.cancelled = !confirm;
        this.message = confirm ? 'Alert confirmed. Watch your inbox.' : this.artist ? 'You have unsubscribed.' : 'Your alert has been cancelled.';
      },
      error: err => {
        this.busy = false;
        this.message = err.error?.message || 'Unable to update your alert. Try again later.';
      }
    });
  }
}
