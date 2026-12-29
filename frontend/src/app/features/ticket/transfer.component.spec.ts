import 'zone.js';
import 'zone.js/testing';
import { TestBed } from '@angular/core/testing';
import { ActivatedRoute, Router } from '@angular/router';
import { BehaviorSubject, Subject, of } from 'rxjs';
import { describe, expect, it, vi } from 'vitest';
import { ApiService } from '../../core/api/api.service';
import { TransferComponent } from './transfer.component';

describe('Opening a second transfer link in the same tab', () => {
  it('discards the buyer form and ignores late replies from the previous link', () => {
    const buyer = '612bb7b5-9e92-499f-999f-1a6cbd35088b';
    const guest = '812bb7b5-9e92-499f-999f-1a6cbd35088b';
    const fragment = new BehaviorSubject('buyer=' + buyer);
    const pending = new Subject<void>();
    const api = {
      inviteRecipient: vi.fn(() => pending),
      acceptTransfer: vi.fn(() => of({ticketId:'new',accessToken:'replacement'}))
    };
    const navigate = vi.fn();
    TestBed.configureTestingModule({ providers: [
      {provide: ActivatedRoute, useValue: {fragment}},
      {provide: Router, useValue: {navigate}},
      {provide: ApiService, useValue: api}
    ] });
    const page = TestBed.runInInjectionContext(() => new TransferComponent());
    page.invite('guest@example.org');
    expect(api.inviteRecipient).toHaveBeenCalledWith(buyer,'guest@example.org');
    fragment.next('guest=' + guest);
    pending.next();
    expect(page.invited).toBe(false);
    expect(page.busy).toBe(false);
    expect(page.buyer).toBe(false);
    expect(api.acceptTransfer).not.toHaveBeenCalled();
    page.accept('Guest');
    expect(api.acceptTransfer).toHaveBeenCalledWith(guest,'Guest');
    expect(navigate).toHaveBeenCalledWith(['/ticket','new'],{fragment:'access=replacement',replaceUrl:true});
    fragment.next('invalid');
    expect(page.token).toBe('');
  });
});
