// Checkout accepts an optional ten-digit Indian phone. Only the hosted widget needs E.164.
export function razorpayContact(input: string | null | undefined): {contact?: string} {
  const phone = input?.trim();
  return phone && /^[6-9][0-9]{9}$/.test(phone) ? {contact: '+91' + phone} : {};
}
