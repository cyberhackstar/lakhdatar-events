import 'zone.js';
import 'zone.js/testing';
import { signal } from '@angular/core';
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
  const disconnected = signal(false);
  const session = {preparing, disconnected, forget:vi.fn(), revoke:vi.fn(),
    refresh:vi.fn(async () => disconnected.set(false))};
  TestBed.configureTestingModule({providers: [
    { provide: ApiService, useValue: { scan } },
    { provide: Router, useValue: {} },
    { provide: ActivatedRoute, useValue: {} },
    { provide: GateSession, useValue: session }
  ]});
  const component = TestBed.runInInjectionContext(() => new ScannerComponent());
  component.eventId = 'test';
  return { component, scan, reply, preparing, session };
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

  it('suspends decoding during verification and resumes the same camera once', () => {
    const {component, scan, reply} = scanner();
    const camera = {pause:vi.fn(), resume:vi.fn(), stop:vi.fn()};
    Object.assign(component, {scanner:camera, started:true});
    component.onScan('ticket-one');
    component.resume();
    component.onScan('ticket-two');
    expect(camera.pause).toHaveBeenCalledWith(false);
    expect(camera.resume).not.toHaveBeenCalled();
    expect(scan).toHaveBeenCalledTimes(1);
    reply.next({result:'ACCEPTED'});
    reply.complete();
    component.resume();
    expect(camera.resume).toHaveBeenCalledTimes(1);
    expect(camera.stop).not.toHaveBeenCalled();
    expect(component.state).toBe('scanning');
  });

  it('rechecks connectivity after a lost response without replaying a scan', async () => {
    const {component, scan, reply, session} = scanner();
    component.onScan('ticket-one');
    reply.error({status:0});
    expect(component.state).toBe('network-error');
    expect(session.revoke).toHaveBeenCalledOnce();
    expect(component.result).toBeNull();
    component.resume();
    await Promise.resolve();
    expect(session.refresh).toHaveBeenCalledOnce();
    expect(scan).toHaveBeenCalledTimes(1);
    expect(component.state).toBe('scanning');
    component.ngOnDestroy();
  });

  it('does not infer an admission decision from a proxy error or a late callback', () => {
    const {component, scan, reply, session} = scanner();
    component.onScan('ticket-one');
    reply.error({status:504});
    expect(session.revoke).toHaveBeenCalledOnce();
    expect(component.state).toBe('network-error');
    expect(component.result).toBeNull();
    component.ngOnDestroy();
    component.state='scanning';
    component.onScan('late-frame');
    expect(scan).toHaveBeenCalledTimes(1);
  });

  it('uses nearest rank without reordering device timings', () => {
    const { component } = scanner();
    component.scanTimes.push(...Array.from({length:20}, (_,i) => 20-i));
    expect(component.p95).toBe(19);
    expect(component.scanTimes.at(-1)).toBe(1);
  });
});
