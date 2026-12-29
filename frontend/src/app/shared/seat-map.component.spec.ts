import 'zone.js';
import 'zone.js/testing';
import { TestBed } from '@angular/core/testing';
import { describe, expect, it } from 'vitest';
import { of } from 'rxjs';
import { ApiService } from '../core/api/api.service';
import { SeatMapComponent, seatRows } from './seat-map.component';

describe('Assigned seating', () => {
  it('matches server row labels, including incomplete final rows', () => {
    expect(seatRows(5,3)).toEqual([['A1','A2','A3'],['B1','B2']]);
    expect(seatRows(936,36)[25][35]).toBe('Z36');
    expect(seatRows(937,36)).toEqual([]);
    expect(seatRows(100,0)).toEqual([]);
  });

  it('prevents selecting occupied seats or exceeding the limit and handles a lost seat', () => {
    let taken = ['A2'];
    TestBed.configureTestingModule({providers:[{provide:ApiService,useValue:{occupiedSeats:()=>of(taken)}}]});
    const fixture = TestBed.createComponent(SeatMapComponent);
    fixture.componentRef.setInput('tier',{id:'tier',seatsPerRow:4,seatCount:8,maxPerOrder:2,minPerOrder:1});
    fixture.componentRef.setInput('selected',[]);
    const map = fixture.componentInstance;
    map.refresh();
    for (const s of ['A1','A2','B2','B3']) map.toggle(s);
    expect(map.draft()).toEqual(['A1','B2']);
    taken = ['A1','A2'];
    map.refresh();
    expect(map.draft()).toEqual(['B2']);
    expect(map.notice()).toContain('removed');
    map.toggle('B2');
    expect(map.draft()).toEqual([]);
  });
});
