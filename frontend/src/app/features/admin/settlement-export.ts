import type { Settlement } from '../../core/api/api.models';

function cell(value:string) {
  const text = /^[\s\u0000-\u001f]*[=+@-]/.test(value) ? "'"+value : value;
  return '"'+text.replace(/"/g,'""')+'"';
}

export function settlementCsv(rows:Settlement[]) {
  const money=(n:number|null)=>n==null?'':(n/100).toFixed(2);
  const header='Event ID,Event,Organizer,Lifecycle,Currency,Gross,Refunds,Net,Commission %,Commission,Payable,Paid,Balance,Pending payments,Ledger discrepancies,Status,Transfer reference,Recorded UTC';
  return [header,...rows.map(r=>[
    cell(r.eventId),cell(r.event),cell(r.organizer),cell(r.eventStatus),cell(r.currency),
    money(r.grossMinor),money(r.refundsMinor),money(r.netMinor),money(r.rateBps),money(r.commissionMinor),
    money(r.payableMinor),money(r.paidMinor),money(r.balanceMinor),r.pending,r.discrepancies,
    cell(r.status),cell(r.reference||''),cell(r.recordedAt||'')
  ].join(','))].join('\r\n');
}
