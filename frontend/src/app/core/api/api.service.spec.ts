import 'zone.js';
import 'zone.js/testing';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ApiService } from './api.service';
import { API_BASE_URL } from './api.tokens';

describe('ApiService request contracts', () => {
  let api: ApiService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        ApiService,
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: API_BASE_URL, useValue: '/api/v1' }
      ]
    });
    api = TestBed.inject(ApiService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('quotes a code without sending customer details or putting the code in the URL', () => {
    const items = [{ticketTypeId:'front', quantity:1, seats:['B4']}];
    api.quoteOffer('event','EARLY20',items).subscribe();
    const request = http.expectOne('/api/v1/public/checkout/offer');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({eventId:'event', code:'EARLY20', items});
    request.flush({code:'EARLY20', percentOff:20, subtotalMinor:10000, discountMinor:2000, payableMinor:8000});
  });

  it('saves and disables offers for the selected event only', () => {
    const offer = {code:'EARLY20', percentOff:20, minimumMinor:10000, expiresAt:'2030-01-01T00:00:00Z'};
    api.setOffer('event',offer).subscribe();
    const save = http.expectOne('/api/v1/admin/events/event/offer');
    expect(save.request.method).toBe('PUT');
    expect(save.request.body).toEqual(offer);
    save.flush(null);
    api.setOffer('event',null).subscribe();
    const remove = http.expectOne('/api/v1/admin/events/event/offer');
    expect(remove.request.method).toBe('DELETE');
    remove.flush(null);
  });

  it('omits undefined admin event filters instead of sending the literal string undefined', () => {
    api.adminEventsCursor({ q: undefined, status: undefined, cursor: undefined, size: 50 }).subscribe();
    const req = http.expectOne('/api/v1/admin/events/cursor?size=50');
    expect(req.request.params.has('q')).toBe(false);
    expect(req.request.params.has('status')).toBe(false);
    expect(req.request.params.has('cursor')).toBe(false);
    req.flush({ items: [], nextCursor: null, hasNext: false, size: 50, total: 0 });
  });

  it('accepts the typed EventQuery model and preserves false/zero values', () => {
    api.events({ q: undefined, featured: false, page: 0, size: 20 }).subscribe();
    const req = http.expectOne('/api/v1/public/events?featured=false&page=0&size=20');
    expect(req.request.params.has('q')).toBe(false);
    expect(req.request.params.get('featured')).toBe('false');
    expect(req.request.params.get('page')).toBe('0');
    expect(req.request.params.get('size')).toBe('20');
    req.flush({ items: [], page: 0, size: 20, totalPages: 0, totalElements: 0 });
  });


  it('requests attendee CSV through the authenticated API path as a blob', () => {
    api.attendeesCsv('event-123').subscribe();
    const req = http.expectOne('/api/v1/admin/events/event-123/attendees.csv');
    expect(req.request.responseType).toBe('blob');
    req.flush(new Blob(['name,email\nGuest,guest@example.com\n'], { type: 'text/csv' }));
  });

  it('keeps real optional filter values', () => {
    api.allIssuedTicketsCursor({ q: 'bhawesh', status: 'ACTIVE', source: 'PUBLIC', eventId: undefined, size: 25 }).subscribe();
    const req = http.expectOne(r => r.url === '/api/v1/admin/tickets/cursor' && r.params.get('q') === 'bhawesh');
    expect(req.request.params.get('status')).toBe('ACTIVE');
    expect(req.request.params.get('source')).toBe('PUBLIC');
    expect(req.request.params.get('size')).toBe('25');
    expect(req.request.params.has('eventId')).toBe(false);
    req.flush({ items: [], nextCursor: null, hasNext: false, size: 25, total: 0 });
  });
});
