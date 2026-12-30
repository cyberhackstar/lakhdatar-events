const { test, expect } = require('@playwright/test');
const { required } = require('./helpers');

test.describe('staff scanner browser qualification', () => {
  test('staff can reach the event-day scanner on the actual browser profile', async ({ page }) => {
    const email = required('E2E_STAFF_EMAIL');
    const password = required('E2E_STAFF_PASSWORD');
    const eventId = required('E2E_EVENT_ID');

    await page.goto('/login', { waitUntil: 'domcontentloaded' });
    await page.getByLabel('Email').fill(email);
    await page.getByLabel('Password').fill(password);
    await page.getByRole('button', { name: /sign in/i }).click();
    await page.waitForURL(/\/staff(\/|$)/, { timeout: 20_000 });

    await page.goto(`/staff/events/${encodeURIComponent(eventId)}/scanner?gate=Main%20Gate&eventName=Enterprise%20E2E`, { waitUntil: 'domcontentloaded' });
    await expect(page.locator('.scanner')).toBeVisible();
    await expect(page.locator('.online')).toBeVisible();
    await expect(page.locator('.scanner footer span')).toHaveText(['Gate Main Gate', 'Live validation']);
    // The camera card is visible during startup, then hidden in place on denial.
    // Wait for a live frame or the fallback before choosing the active button.
    const fallback = page.getByRole('heading', { name: 'Camera unavailable' });
    const video = page.locator('#qr-reader video');
    await expect.poll(async () =>
      await fallback.isVisible() || await video.evaluateAll(elements =>
        elements.some(v => !v.paused && v.readyState >= HTMLMediaElement.HAVE_CURRENT_DATA)
      ), { timeout: 15_000, message: 'Camera should stream or offer manual entry' }
    ).toBe(true);

    await page.getByRole('button', {
      name: await fallback.isVisible() ? 'Manual entry' : 'Enter ticket code manually',
      exact: true,
    }).click();
    const dialog = page.getByRole('dialog', { name: 'Enter ticket code' });
    await expect(dialog).toBeVisible();
    await expect(dialog.getByRole('textbox', { name: 'Ticket code' })).toHaveAttribute('maxlength', '512');
  });
});
