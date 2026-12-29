import 'zone.js';
import 'zone.js/testing';
import { TestBed } from '@angular/core/testing';
import { FormArray, FormControl } from '@angular/forms';
import { describe, expect, it } from 'vitest';
import { VenueDesignerComponent } from './venue-designer.component';

describe('Venue designer', () => {
  it('updates submitted order and keeps standing tickets outside the layout', () => {
    const fixture = TestBed.createComponent(VenueDesignerComponent);
    const vip = new FormControl({name:'VIP', seatsPerRow:8, totalQuantity:17});
    const standing = new FormControl({name:'Standing', seatsPerRow:null, totalQuantity:40});
    const rear = new FormControl({name:'Rear', seatsPerRow:4, totalQuantity:105});
    const tickets = new FormArray([vip, standing, rear]);
    fixture.componentRef.setInput('tickets', tickets);
    fixture.detectChanges();
    const designer = fixture.componentInstance;
    expect(designer.rows(vip)).toBe(3);
    expect(designer.rows(rear)).toBe(0);
    expect(designer.sections()).toEqual([vip, rear]);
    fixture.nativeElement.querySelector('[aria-label="Move VIP back"]').click();
    expect(tickets.getRawValue().map(t => t?.name)).toEqual(['Standing', 'Rear', 'VIP']);
    designer.dragged = vip;
    designer.drop({preventDefault() {}} as DragEvent, rear);
    expect(designer.sections()).toEqual([vip, rear]);
    expect(tickets.dirty).toBe(true);
  });
});
