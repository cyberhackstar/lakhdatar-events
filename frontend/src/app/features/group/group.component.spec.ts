import 'zone.js';
import 'zone.js/testing';
import { describe, expect, it } from 'vitest';
import { EventView, TicketTypeView } from '../../core/api/api.models';
import { canJoin } from './group.component';

describe('Group booking eligibility',()=>{
  const event={salesState:'AVAILABLE'} as EventView;
  const type={status:'ACTIVE',minPerOrder:1,availableQuantity:1} as TicketTypeView;
  const expiry='2030-01-01T00:00:00Z';
  const now=Date.parse(expiry)-1000;

  it('allows only single general admission tickets with remaining inventory',()=>{
    expect(canJoin(event,type,expiry,now)).toBe(true);
    expect(canJoin(event,{...type,minPerOrder:2},expiry,now)).toBe(false);
    expect(canJoin(event,{...type,seatsPerRow:5},expiry,now)).toBe(false);
    expect(canJoin(event,{...type,availableQuantity:0},expiry,now)).toBe(false);
  });

  it('closes at the exact invitation and ticket sale deadlines',()=>{
    expect(canJoin(event,type,expiry,now+1000)).toBe(false);
    expect(canJoin(event,{...type,saleEndsAt:new Date(now).toISOString()},expiry,now)).toBe(false);
    expect(canJoin(event,{...type,saleStartsAt:expiry},expiry,now)).toBe(false);
    expect(canJoin({...event,salesState:'SOLD_OUT'},type,expiry,now)).toBe(false);
  });
});
