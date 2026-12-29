import 'zone.js';
import 'zone.js/testing';
import { TestBed } from '@angular/core/testing';
import { ActivatedRoute, Router } from '@angular/router';
import { describe, expect, it, vi } from 'vitest';
import { ApiService } from '../../core/api/api.service';
import { EventView } from '../../core/api/api.models';
import { SeoService } from '../../core/seo/seo.service';
import { BookingStoreService } from '../../shared/booking-store.service';
import { EventPageComponent } from './event-page.component';

describe('Selection at checkout', () => {
  it('requires review if a pass expires and blocks checkout after event sales close', () => {
    const navigate = vi.fn(), setCart = vi.fn();
    TestBed.configureTestingModule({ providers: [
      { provide: ApiService, useValue: {} }, { provide: ActivatedRoute, useValue: {} },
      { provide: Router, useValue: { navigate } }, { provide: SeoService, useValue: {} },
      { provide: BookingStoreService, useValue: { setCart } }
    ] });
    const page = TestBed.runInInjectionContext(() => new EventPageComponent());
    const expired = new Date(Date.now() - 1000).toISOString();
    const pass = { status: 'ACTIVE', minPerOrder: 1, maxPerOrder: 5, availableQuantity: 5 };
    const event = { slug: 'concert', salesState: 'AVAILABLE', startsAt: new Date(Date.now() + 60000).toISOString(),
      ticketTypes: [{ ...pass, id: 'a', saleEndsAt: expired }, { ...pass, id: 'b' }] } as EventView;
    page.event.set(event);
    page.cart.set(new Map([['a', 1], ['b', 2]]));
    page.nowMs.set(Date.now() - 2000);
    page.continueToCheckout();
    expect(navigate).not.toHaveBeenCalled();
    expect(setCart).not.toHaveBeenCalled();
    expect(page.review()).toBe(true);
    expect(page.cartCount()).toBe(2);
    const sold = { ...event.ticketTypes[1], availableQuantity: 1, minPerOrder: 2 };
    expect(page.canJoin(event,sold)).toBe(true);
    expect(page.canJoin(event,{ ...sold, status:'PAUSED' })).toBe(false);
    expect(page.canJoin(event,{ ...sold, saleEndsAt:expired })).toBe(false);
    expect(page.canJoin({ ...event, bookingEndsAt:expired },sold)).toBe(false);
    expect(page.canJoin({ ...event, salesState:'CANCELLED' },sold)).toBe(false);
    page.continueToCheckout();
    expect(setCart).toHaveBeenCalledWith([{ ticketTypeId: 'b', quantity: 2 }]);
    expect(navigate).toHaveBeenCalledTimes(1);
    page.event.set({ ...event, bookingEndsAt: expired });
    page.continueToCheckout();
    expect(navigate).toHaveBeenCalledTimes(1);
  });
});
