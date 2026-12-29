import { Component, Input } from '@angular/core';

@Component({
  selector: 'lk-brand-mark',
  standalone: true,
  template: `
    <img src="/assets/neelaEvents.svg" alt="" [style.height.px]="height * 0.78" />
    <strong>neela<span>Events</span></strong>
    @if (label && label !== 'Events') { <small>{{ label }}</small> }
  `,
  styles: [`
    :host{display:inline-flex;align-items:center;gap:9px;line-height:1;color:inherit;white-space:nowrap}
    img{width:auto;max-height:38px}strong{font:750 23px/1.1 var(--sans,system-ui);letter-spacing:-1px;text-transform:none}
    span{font-weight:500}small{font-size:12px}
  `]
})
export class BrandMarkComponent {
  @Input() label = 'Events';
  @Input() height = 30;
}
