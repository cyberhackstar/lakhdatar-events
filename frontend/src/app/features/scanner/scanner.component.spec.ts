import 'zone.js';
import 'zone.js/testing';
import { TestBed } from '@angular/core/testing';
import { ActivatedRoute, Router } from '@angular/router';
import { describe, expect, it, vi } from 'vitest';
import { Subject } from 'rxjs';
import { ApiService } from '../../core/api/api.service';
import { GateSession } from './gate-session';
import { ScannerComponent } from './scanner.component';

function scanner() {
  const reply = new Subject<{result: string}>();
  const scan = vi.fn(() => reply.asObservable());
  const preparing = vi.fn(() => false);
  TestBed.configureTestingModule({providers: [
    { provide: ApiService, useValue: { scan } },
    { provide: Router, useValue: {} },
    { provide: ActivatedRoute, useValue: {} },
    { provide: GateSession, useValue: { preparing, disconnected: () => false, forget: vi.fn() } }
  ]});
  const component = TestBed.runInInjectionContext(() => new ScannerComponent());
  component.eventId = 'test';
  return { component, scan, reply, preparing };
}

describe('Gate scanner', () => {
  it('keeps a rapid manual repeat editable without sending a second request', () => {
    const { component, scan, reply } = scanner();
    component.onScan('example');
    component.openManual();
    expect(component.manualOpen).toBe(false);
    reply.next({result: 'ACCEPTED'});
    reply.complete();
    component.state = 'scanning';
    component.openManual();
    component.manualToken = 'example';
    component.submitManual();
    expect(component.manualOpen).toBe(true);
    expect(component.manualError).toContain('just scanned');
    expect(scan).toHaveBeenCalledTimes(1);
    expect(component.scanTimes).toHaveLength(1);
  });

  it('ignores camera callbacks during manual entry and retains the code during preparation', () => {
    const { component, scan, preparing } = scanner();
    component.openManual();
    component.onScan('stale');
    component.manualToken = 'ticket';
    preparing.mockReturnValue(true);
    component.submitManual();
    expect(component.manualOpen).toBe(true);
    expect(scan).not.toHaveBeenCalled();
    preparing.mockReturnValue(false);
    component.submitManual();
    expect(scan).toHaveBeenCalledWith('test', 'Main Gate', 'ticket');
  });

  it('uses nearest rank without reordering device timings', () => {
    const { component } = scanner();
    component.scanTimes.push(...Array.from({length:20}, (_,i) => 20-i));
    expect(component.p95).toBe(19);
    expect(component.scanTimes.at(-1)).toBe(1);
  });
});
