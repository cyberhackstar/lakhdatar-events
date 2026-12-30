import 'zone.js';
import 'zone.js/testing';
import { razorpayContact } from './razorpay-contact';

describe('Razorpay prefill', () => {
  it('qualifies the phone for the international widget', () => {
    expect(razorpayContact(' 9000090000 ')).toEqual({contact: '+919000090000'});
  });

  it('does not send a blank, malformed or double-prefixed contact', () => {
    for (const value of [undefined, null, '', '  ', '12345', '+919000090000']) {
      expect(razorpayContact(value)).toEqual({});
    }
  });
});
