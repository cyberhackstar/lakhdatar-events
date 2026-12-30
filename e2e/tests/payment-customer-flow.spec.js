'use strict';

const { test, expect } = require('@playwright/test');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');

const STAGING_ORIGIN = 'https://staging-events.neelastack.com';
const CHECK_DEFS = [
  { id: 'sandbox_payment', name: 'A Cashfree sandbox payment reaches CONFIRMED' },
  { id: 'exactly_one_ticket', name: 'Exactly one ticket is issued for the paid order' },
  { id: 'order_number_display', name: 'Payment result displays the neelaEvents order number' },
  { id: 'transaction_id_display', name: 'Payment result displays the verified provider transaction ID' },
  { id: 'ticket_email_references', name: 'Ticket email contains the order number and provider transaction ID' },
  { id: 'same_email_recovery', name: 'Ticket recovery succeeds with the same checkout email' },
  { id: 'replay_safety', name: 'Repeated verification is idempotent and anonymous replay exposes no ticket credentials' },
  { id: 'ledger_reconciliation', name: 'One sale and one matching Cashfree sandbox refund balance to zero' },
];

class QualificationError extends Error {}

function guard(condition, message) {
  if (!condition) throw new QualificationError(message);
}

function sandboxCashfreeHost(hostname) {
  const host = String(hostname || '').toLowerCase();
  return host === 'sandbox.cashfree.com'
    || host === 'payments-test.cashfree.com'
    || host.endsWith('.sandbox.cashfree.com')
    || host.endsWith('.test.cashfree.com');
}

function hasCredentialFields(value) {
  if (!value || typeof value !== 'object') return false;
  if (Array.isArray(value)) return value.some(hasCredentialFields);
  return Object.entries(value).some(([key, nested]) => {
    if (/(^|_)(access.?token|ticket.?token|qr.?token|credential|secret|password)(_|$)/i.test(key)) return true;
    return hasCredentialFields(nested);
  });
}

function isSandboxFrame(frame) {
  try {
    const url = new URL(frame.url());
    return url.protocol === 'https:' && sandboxCashfreeHost(url.hostname);
  } catch { return false; }
}

async function findVisibleInFrames(page, selectors) {
  for (const frame of page.frames()) {
    if (!isSandboxFrame(frame)) continue;
    for (const selector of selectors) {
      try {
        const locator = frame.locator(selector).filter({ visible: true }).first();
        if (await locator.isVisible()) return locator;
      } catch {
        // A provider frame can disappear while checkout navigates; continue with the other frames.
      }
    }
  }
  return null;
}

async function waitForVisibleInFrames(page, selectors, timeoutMs = 15000) {
  const deadline = Date.now() + timeoutMs;
  do {
    const locator = await findVisibleInFrames(page, selectors);
    if (locator) return locator;
    if (Date.now() < deadline) await page.waitForTimeout(400);
  } while (Date.now() < deadline);
  return null;
}

// Use only the synthetic bank listed in Cashfree's sandbox guide. Never choose
// a real institution or supply banking credentials. All business checks still
// depend on the application independently confirming the payment.
async function payWithTestBank(page, setStep, returned, failAttempt = false) {
  const method = await waitForVisibleInFrames(page, [
    'text=/^net *banking$/i', 'button:has-text("Net Banking")', '[role="button"]:has-text("Netbanking")',
    '[role="tab"]:has-text("Net Banking")',
  ], 5000);
  if (!method) return false;
  await setStep('select_cashfree_test_bank');
  await method.click({ timeout: 5000 });
  const bankLabels = ['text=/^test *bank$/i', '[aria-label="TEST Bank" i]'];
  let bank = await waitForVisibleInFrames(page, bankLabels, 2000);
  if (!bank) {
    const all = await findVisibleInFrames(page, ['text=/^(view |show )?all banks$/i', 'text=/^other banks$/i']);
    if (all) await all.click({ timeout: 4000 });
    const search = await findVisibleInFrames(page, ['input[placeholder*="bank" i]', 'input[type="search"]']);
    if (search) await search.fill('TEST Bank');
    bank = await waitForVisibleInFrames(page, bankLabels, 4000);
  }
  if (!bank) return false;
  await bank.click({ timeout: 5000 });
  await setStep('wait_for_test_bank_simulator');
  let paid = false;
  let simulationSubmitted = false;
  const deadline = Date.now() + 30000;
  while (Date.now() < deadline) {
    if (returned(new URL(page.url()))) return true;
    for (const candidate of page.context().pages()) {
      if (!isSandboxFrame(candidate)) continue;
      // The TEST Bank simulator displays a synthetic value in its input hint.
      // Never query an inbox or fill a challenge on any live banking origin.
      if (paid && !simulationSubmitted && new URL(candidate.url()).origin === 'https://payments-test.cashfree.com') {
        const field = candidate.locator('input[placeholder^="Enter OTP " i]:visible');
        if (await field.count() === 1) {
          const hint = (await field.getAttribute('placeholder'))?.trim().match(/^Enter OTP ([0-9]{4,8})$/i);
          const submit = candidate.getByRole('button', { name: /^(submit|verify|confirm)$/i });
          if (!hint || await submit.count() !== 1) return false;
          // The simulator can relabel Submit or navigate automatically on the last digit.
          // Pin the original controls so a later screen never receives the hint or a second submit.
          const input = await field.elementHandle();
          const button = await submit.elementHandle();
          await setStep('confirm_test_bank_hint');
          if (new URL(candidate.url()).origin !== 'https://payments-test.cashfree.com') return false;
          await input.fill('');
          await input.type(hint[1], { delay: 60 });
          simulationSubmitted = true;
          if (candidate.isClosed() || returned(new URL(page.url()))
              || new URL(candidate.url()).origin !== 'https://payments-test.cashfree.com'
              || !await input.isVisible()) continue;
          if (await input.inputValue() !== hint[1]) {
            throw new QualificationError('TEST Bank did not retain the displayed simulation code.');
          }
          // TEST Bank can require an explicit simulated outcome as well as the hint.
          // A selected outcome is never evidence that the order is paid.
          await input.press('Tab');
          if (candidate.isClosed() || returned(new URL(page.url()))
              || new URL(candidate.url()).origin !== 'https://payments-test.cashfree.com'
              || !await input.isVisible()) continue;
          const pattern = failAttempt ? /^\s*(?:payment\s+)?(?:failed|failure|fail)\s*$/i
            : /^\s*(?:(?:payment|transaction|simulate)\s+)?success(?:ful)?(?:\s+payment)?\s*$/i;
          const outcome = candidate.getByText(pattern).filter({ visible: true });
          const chooser = candidate.locator('[role="combobox"]:visible, [aria-haspopup="listbox"]:visible').or(
            candidate.getByText(/^(?:please\s+)?(?:select|choose)\b[\s\w-]{0,42}\b(?:status|response|outcome|result|scenario)\b[\s\w.*:-]{0,20}$/i)
          ).filter({ visible: true });
          const statusLabel = candidate.locator('label:visible').filter({ hasText: /status|response|outcome|scenario/i });
          const native = candidate.locator('select:visible').filter({ has: candidate.locator('option').filter({hasText: pattern}) });
          const describeStatus = async () => {
            // Only report fixed UI vocabulary. Do not export text, identifiers or values.
            const vocabulary = ['select','choose','transaction','response','payment','status','simulate',
              'error','code','reason','insufficient','funds','balance','bank','decline','declined',
              'invalid','otp','user','dropped','cancelled','simulation','success','successful','pending','failed','failure','result','outcome','scenario','submit'];
            const controls = await candidate.locator('label, [role=option], [role=combobox], div, span, li, p, button')
              .evaluateAll((nodes, terms) => nodes.filter(n => n.getClientRects().length && n.innerText?.length < 65)
                .map(n => [n.tagName, ...n.innerText.toLowerCase().split(/[^a-z]+/).filter(t => terms.includes(t))])
                .filter(entry => entry.length > 1).slice(0, 25), vocabulary);
            console.log('[payment-qualification] SIMULATOR_CONTROLS', JSON.stringify(controls));
          };
          if (await native.count() === 1) {
            await setStep('choose_native_test_bank_result');
            await native.selectOption({ label: (await native.locator('option').filter({hasText: pattern}).innerText()).trim() });
          } else {
            if (await outcome.count() === 0 && await button.isDisabled()) {
              await describeStatus();
              if (await chooser.count()) {
                await setStep('open_test_bank_outcomes');
                await chooser.last().click({ timeout: 4000 });
              } else if (await statusLabel.count() === 1) {
                await setStep('open_test_bank_status_label');
                await statusLabel.click({ timeout: 4000 });
              }
            }
            if (failAttempt || await outcome.first().isVisible() || await button.isDisabled()) {
              await setStep(failAttempt ? 'locate_test_bank_failure' : 'locate_test_bank_success');
              try {
                await outcome.first().waitFor({ state: 'visible', timeout: 5000 });
              } catch {
                await describeStatus();
                throw new QualificationError('TEST Bank has no selectable requested outcome.');
              }
              if (await outcome.count() !== 1 || new URL(candidate.url()).origin !== 'https://payments-test.cashfree.com') return false;
              await setStep(failAttempt ? 'select_test_bank_failure' : 'select_test_bank_success');
              await outcome.click({ timeout: 4000 });
            }
          }
          if (failAttempt && await button.isDisabled()) {
            await setStep('select_simulated_decline_reason');
            if (new URL(candidate.url()).origin !== 'https://payments-test.cashfree.com') return false;
            await describeStatus();
            const reason = /insufficient[ _-]*(?:funds|balance)|bank[ _-]*declined?\b|transaction[ _-]*declined|declined by (?:the )?bank|invalid[ _-]*otp/i;
            const select = candidate.locator('select:visible').filter({has: candidate.locator('option', {hasText: reason})});
            if (await select.count() === 1) {
              const label = await select.locator('option', {hasText: reason}).first().innerText();
              await select.selectOption({label: label.trim()});
            } else {
              const menu = candidate.getByText(/^(?:please )?(?:select|choose)\b.{0,36}(?:error|reason|failure|code|scenario)/i)
                .or(candidate.locator('[role="combobox"]:visible, [aria-haspopup="listbox"]:visible'))
                .filter({visible:true});
              if (await menu.count() === 1) await menu.click({timeout: 4000});
              const choice = candidate.getByText(reason).filter({visible:true}).first();
              await choice.click({timeout:4000});
            }
            // Some failure categories require a second, category-specific code.
            const code = candidate.getByRole('button', {name: /^(?:select|choose).*error.*code/i});
            if (await button.isDisabled() && await code.count() === 1 && await code.isEnabled()) {
              if (new URL(candidate.url()).origin !== 'https://payments-test.cashfree.com') return false;
              await setStep('choose_test_bank_decline_code');
              await code.click({timeout:4000});
              const option = candidate.locator('li:visible, [role="option"]:visible')
                .filter({hasNotText:/success|pending|dropped|select|choose/i}).first();
              await option.click({timeout:4000});
            }
            await describeStatus();
          }
          await setStep('submit_test_bank_confirmation');
          try {
            await button.waitForElementState('enabled', { timeout: 5000 });
            if (new URL(candidate.url()).origin !== 'https://payments-test.cashfree.com'
                || !await input.isVisible() || !await button.isVisible()) continue;
            await button.focus();
            await button.press('Enter', { timeout: 5000, noWaitAfter: true });
          } catch (error) {
            if (candidate.isClosed() || returned(new URL(page.url())) || !await input.isVisible()) continue;
            if (error.name === 'TimeoutError' && await button.isDisabled()) {
              throw new QualificationError('TEST Bank kept the confirmation button disabled after input validation.');
            }
            throw error;
          }
          if (failAttempt) return true;
          await setStep('await_test_bank_result');
          continue;
        }
      }
      if (simulationSubmitted || failAttempt) continue;
      const success = await findVisibleInFrames(candidate, [
        'button:text-is("Success")', 'input[type="submit"][value="Success" i]',
        '[role="button"]:text-is("Success")', 'text=/^(simulate |payment |make )?success(ful)?( payment)?$/i',
      ]);
      if (success) {
        await setStep('confirm_test_bank_simulation');
        await success.click({ timeout: 5000 });
        return true;
      }
    }
    if (!paid && isSandboxFrame(page)) {
      const pay = await findVisibleInFrames(page, [
        'button:text-matches("^(Proceed to |Continue to )?Pay( |₹|$)", "i")',
        'button:text-is("Proceed")', 'button:text-is("Make Payment")',
      ]);
      if (pay && await pay.isEnabled()) {
        await setStep('submit_test_bank_payment');
        await pay.click({ timeout: 5000 });
        paid = true;
      }
    }
    await page.waitForTimeout(400);
  }
  return false;
}

function safeDiagnosticValue(value) {
  return String(value || '')
    .replace(/[\r\n\t]+/g, ' ')
    .replace(/\s+/g, ' ')
    .replace(/\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b/gi, '[email]')
    .replace(/\b\d{4,}\b/g, '[number]')
    .trim()
    .slice(0, 80);
}

async function cashfreeCheckoutDiagnostics(page) {
  const frames = page.frames().slice(0, 8);
  const frameReports = [];
  for (const frame of frames) {
    let host = 'unknown';
    try { host = new URL(frame.url()).hostname; } catch { /* retain safe placeholder */ }
    let rawControls = [];
    try {
      rawControls = await frame.locator('input,button,[role="button"],[role="tab"],label,select')
        .evaluateAll((nodes) => nodes.filter((node) => {
          const style = getComputedStyle(node);
          const rect = node.getBoundingClientRect();
          return style.display !== 'none' && style.visibility !== 'hidden'
            && rect.width > 0 && rect.height > 0;
        }).slice(0, 40).map((node) => ({
          tag: node.tagName.toLowerCase(),
          role: node.getAttribute('role') || '',
          type: node.getAttribute('type') || '',
          name: node.getAttribute('name') || '',
          placeholder: node.getAttribute('placeholder') || '',
          ariaLabel: node.getAttribute('aria-label') || '',
          autocomplete: node.getAttribute('autocomplete') || '',
          text: (['BUTTON', 'LABEL'].includes(node.tagName) || node.getAttribute('role') === 'button') ? (node.innerText || '').slice(0, 200) : '',
        })));
    } catch { /* a frame may navigate while diagnostics are sampled */ }
    frameReports.push({
      host: safeDiagnosticValue(host),
      controls: rawControls.map((control) => ({
        tag: control.tag,
        role: safeDiagnosticValue(control.role),
        type: safeDiagnosticValue(control.type),
        name: safeDiagnosticValue(control.name),
        placeholder: safeDiagnosticValue(control.placeholder),
        ariaLabel: safeDiagnosticValue(control.ariaLabel),
        autocomplete: safeDiagnosticValue(control.autocomplete),
        labelLength: control.text.length,
        netBanking: /net *banking/i.test(control.text),
        testBank: /test *bank/i.test(control.text),
        simulator: /success|simulate/i.test(control.text),
        labelMentionsUpi: /\bupi\b/i.test(control.text),
        labelMentionsCard: /\bcard\b/i.test(control.text),
        labelMentionsPay: /\bpay\b/i.test(control.text),
      })),
    });
  }
  let pageHost = 'unknown';
  try { pageHost = new URL(page.url()).hostname; } catch { /* retain safe placeholder */ }
  return { pageHost: safeDiagnosticValue(pageHost), frameCount: page.frames().length, frames: frameReports };
}

async function mailSlurpRequest(apiKey, method, resource, body, timeoutMs = 30000) {
  let response;
  try {
    response = await fetch('https://api.mailslurp.com' + resource, {
      method,
      headers: {
        'x-api-key': apiKey,
        Accept: 'application/json',
        ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch {
    throw new QualificationError('Mail inbox service was unreachable or timed out.');
  }
  if (!response.ok) {
    // Never echo response bodies or request headers; they can contain mailbox identifiers.
    throw new QualificationError('Mail inbox service returned HTTP ' + response.status + '.');
  }
  if (response.status === 204) return {};
  try {
    return await response.json();
  } catch {
    throw new QualificationError('Mail inbox service returned an invalid response.');
  }
}

test.describe('automated staging customer payment qualification', () => {
  test.describe.configure({ mode: 'serial', retries: 0 });

  test('complete all eight customer payment-flow checks using a disposable Cashfree sandbox order', async ({ page, browser }) => {
    test.skip(process.env.E2E_PAYMENT_FLOW !== 'true', 'Only the dedicated staging payment-flow workflow runs this stateful test.');
    test.setTimeout(15 * 60 * 1000);
    // Bound locator actions so a stuck browser interaction reports a phase instead of consuming all 15 minutes.
    page.setDefaultTimeout(20_000);
    page.setDefaultNavigationTimeout(45_000);

    const resultPath = process.env.E2E_PAYMENT_RESULT_PATH
      || path.join(os.tmpdir(), 'neelastack-payment-flow-result.json');
    const declaredReleaseSha = String(process.env.E2E_EXPECTED_RELEASE_SHA || '');
    const checks = CHECK_DEFS.map((item) => ({ ...item, status: 'NOT_RUN', detail: 'Not run.' }));
    const report = {
      schemaVersion: 1,
      qualification: 'STAGING_CUSTOMER_PAYMENT_FLOW',
      status: 'INCOMPLETE',
      startedAtUtc: new Date().toISOString(),
      updatedAtUtc: new Date().toISOString(),
      workflowSha: process.env.GITHUB_SHA || null,
      declaredStagingReleaseSha: declaredReleaseSha || null,
      targetOrigin: STAGING_ORIGIN,
      provider: 'CASHFREE_SANDBOX',
      amountMinorUnitsExpected: 10000,
      currencyExpected: 'INR',
      checks,
      blockers: [],
      testStatus: 'PENDING',
      mailboxCleanupStatus: 'PENDING',
      fixtureCleanupStatus: 'PENDING',
      notes: [
        'The reported result describes the protected staging endpoint exercised by this run.',
        'declaredStagingReleaseSha, if supplied, is for traceability only and is not an attested runtime build marker.',
        'Payment/session data, ticket access credentials, customer email, order number and transaction ID are intentionally omitted.',
      ],
    };
    let activeCheck = 'sandbox_payment';
    let activeStep = '';
    let inboxId = '';
    let inboxEmail = '';
    let mailboxCleanupStatus = 'PENDING';
    let flowFailed = false;
    let adminContext = null;

    function recomputeStatus() {
      const hasFailure = report.blockers.length > 0
        || report.testStatus === 'FAIL'
        || mailboxCleanupStatus === 'FAIL'
        || report.fixtureCleanupStatus === 'FAIL'
        || checks.some((item) => item.status === 'FAIL');
      const complete = report.testStatus === 'PASS'
        && mailboxCleanupStatus === 'PASS'
        && report.fixtureCleanupStatus === 'PASS'
        && checks.every((item) => item.status === 'PASS');
      report.status = hasFailure ? 'FAIL' : complete ? 'PASS' : 'INCOMPLETE';
      report.mailboxCleanupStatus = mailboxCleanupStatus;
      report.updatedAtUtc = new Date().toISOString();
    }

    async function saveReport() {
      recomputeStatus();
      try {
        await fs.mkdir(path.dirname(resultPath), { recursive: true });
        await fs.writeFile(resultPath, JSON.stringify(report, null, 2) + '\n', { mode: 0o600 });
      } catch {
        throw new QualificationError('The sanitized machine-readable result could not be written.');
      }
    }

    async function setStep(name) {
      if (activeStep && activeStep !== name) report.lastCompletedStep = activeStep;
      activeStep = name;
      report.currentStep = name;
      report.currentStepStartedAtUtc = new Date().toISOString();
      console.log('[payment-qualification] STEP_START ' + name);
      await saveReport();
    }

    async function markPass(id, detail) {
      const check = checks.find((item) => item.id === id);
      check.status = 'PASS';
      check.detail = detail;
      await saveReport();
    }

    function markActiveFailure(detail) {
      const check = checks.find((item) => item.id === activeCheck);
      if (check && check.status === 'NOT_RUN') {
        check.status = 'FAIL';
        check.detail = detail;
      }
    }

    function providerReturnUrl(url) {
      return url.origin === STAGING_ORIGIN
        && url.pathname === '/payment/success'
        && Boolean(url.searchParams.get('order_id'));
    }

    try {
      await setStep('preflight_and_inbox_setup');
      guard((process.env.E2E_ENV || '').toLowerCase() === 'staging',
        'Preflight blocked: E2E_ENV must be staging.');
      guard(process.env.E2E_BASE_URL === STAGING_ORIGIN,
        'Preflight blocked: the target must be the exact protected staging origin.');
      guard(process.env.E2E_RUN_MUTATIONS === 'true',
        'Preflight blocked: the disposable-fixture mutation gate is not enabled.');
      guard(process.env.E2E_PAYMENT_PROVIDER === 'CASHFREE',
        'Preflight blocked: the generated fixture provider is not Cashfree.');
      guard(Boolean(process.env.E2E_ADMIN_BEARER) && Boolean(process.env.E2E_EVENT_ID)
        && Boolean(process.env.E2E_EVENT_SLUG) && Boolean(process.env.E2E_TICKET_TYPE_ID),
      'Preflight blocked: automatic disposable fixture provisioning did not provide its required references.');
      const mailApiKey = String(process.env.E2E_MAILSLURP_API_KEY || '');
      guard(mailApiKey.length >= 12,
        'Preflight blocked: E2E_MAILSLURP_API_KEY is missing from the protected staging environment.');

      activeCheck = 'ticket_email_references';
      const inboxName = 'neelastack-staging-payment-flow-' + String(process.env.GITHUB_RUN_ID || Date.now());
      const inbox = await mailSlurpRequest(
        mailApiKey,
        'POST',
        '/inboxes?name=' + encodeURIComponent(inboxName) + '&expiresIn=3600000',
        undefined,
      );
      inboxId = String(inbox.id || inbox.inboxId || '');
      inboxEmail = String(inbox.emailAddress || '');
      guard(Boolean(inboxId) && /^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(inboxEmail),
        'Could not create a unique disposable email inbox for this qualification run.');

      activeCheck = 'sandbox_payment';
      const eventSlug = String(process.env.E2E_EVENT_SLUG || '');
      guard(/^[a-z0-9][a-z0-9-]{1,100}$/.test(eventSlug),
        'Preflight blocked: the generated disposable event slug is invalid.');

      await setStep('open_disposable_event');
      await page.goto('/events/' + encodeURIComponent(eventSlug), { waitUntil: 'domcontentloaded' });
      const quantityGroup = page.getByRole('group', { name: /Quantity for E2E General/i });
      await setStep('wait_for_ticket_quantity_control');
      try {
        await quantityGroup.waitFor({ state: 'visible', timeout: 30000 });
      } catch {
        throw new QualificationError('The disposable event or its paid ticket type was not bookable.');
      }
      const quantityOutput = quantityGroup.locator('output');
      await setStep('click_increase_ticket_quantity');
      await quantityGroup.getByRole('button', { name: 'Increase' }).click();
      try {
        await expect(quantityOutput).toHaveText('1', { timeout: 10000 });
      } catch {
        throw new QualificationError('Ticket quantity stayed at zero after the Increase click; the event page may not be interactive yet.');
      }

      const continueButton = page.getByRole('button', { name: /Continue to checkout/i }).first();
      await setStep('wait_for_checkout_button_enabled');
      try {
        await expect(continueButton).toBeEnabled({ timeout: 10000 });
      } catch {
        throw new QualificationError('Ticket selection did not enable Continue to checkout; no checkout request was started.');
      }

      await setStep('click_continue_to_checkout');
      await continueButton.click();
      await setStep('wait_for_checkout_route');
      try {
        await page.waitForURL((url) => url.origin === STAGING_ORIGIN && url.pathname === '/checkout', { timeout: 20000 });
      } catch {
        throw new QualificationError('The customer journey did not reach the checkout page.');
      }

      await setStep('fill_customer_name');
      await page.locator('#customerName').fill('Neelastack Payment Qualification');
      await setStep('fill_disposable_customer_email');
      await page.locator('#customerEmail').fill(inboxEmail);
      await setStep('fill_customer_phone');
      await page.locator('#customerPhone').fill('9876543210');
      await setStep('accept_checkout_terms');
      await page.locator('input[formcontrolname="accepted"]').check();

      // Keep only response classifications. No URLs, gateway messages, IDs or session data.
      const redirect = { checkout: 'not-observed', sdk: 'not-observed', hosted: 'not-observed' };
      page.on('response', async response => {
        const url = new URL(response.url());
        if (url.origin === STAGING_ORIGIN && url.pathname === '/api/v1/public/checkout'
            && response.request().method() === 'POST') {
          redirect.checkout = response.status();
          const payload = await response.json().catch(() => null);
          if (response.ok()) {
            redirect.sandbox = payload?.provider === 'CASHFREE' && payload?.providerCheckoutMode === 'sandbox';
            redirect.hasSession = Boolean(payload?.providerSessionId);
          } else {
            const known = ['PAYMENT_PROVIDER_ERROR', 'PAYMENT_PROVIDER_UNAVAILABLE', 'INVALID_CUSTOMER_PHONE',
              'PRICE_CHANGED', 'RATE_LIMITED', 'CHECKOUT_BUSY', 'INVALID_CART', 'SOLD_OUT', 'VALIDATION_ERROR'];
            redirect.code = known.includes(payload?.code) ? payload.code : 'other';
          }
        }
        if (url.hostname === 'sdk.cashfree.com' && response.request().resourceType() === 'script')
          redirect.sdk = response.status();
        if (sandboxCashfreeHost(url.hostname) && response.request().isNavigationRequest())
          redirect.hosted = response.status();
      });
      // The original browser request consumes ld_checkout. Observe it before
      // the redirect, keeping only references in memory and never copying cookies.
      const verifyUrl = STAGING_ORIGIN + '/api/v1/public/checkout/verify';
      const confirmation = page.waitForResponse(async response => {
        if (response.url() !== verifyUrl || response.request().method() !== 'POST' || response.status() !== 200) return false;
        const body = await response.json().catch(() => null);
        return ['CONFIRMED', 'COMPLETED'].includes(body?.status);
      }, { timeout: 360000 }).then(async response => {
        const body = await response.json();
        return {
          orderId: body.orderPublicId, orderNumber: body.orderNumber, transactionId: body.transactionId,
          ticketId: body.tickets?.length === 1 ? body.tickets[0]?.ticketId : null,
        };
      }).catch(() => null);
      const initialCheckout = page.waitForResponse(response =>
        response.url() === STAGING_ORIGIN + '/api/v1/public/checkout'
          && response.request().method() === 'POST', {timeout: 60000})
        .then(response => response.json()).catch(() => null);
      await setStep('click_pay_securely');
      const cashfreeNavigation = page.waitForURL((url) => sandboxCashfreeHost(url.hostname), { timeout: 60000 })
        .then(() => true)
        .catch(() => false);
      await page.getByRole('button', { name: /Pay securely/i }).click();
      await setStep('wait_for_cashfree_sandbox_redirect');
      if (!await cashfreeNavigation) {
        redirect.checkoutAlert = await page.locator('.checkout-error').isVisible().catch(() => false);
        redirect.sdkReady = await page.evaluate(() => typeof window.Cashfree === 'function').catch(() => false);
        console.log('[payment-qualification] REDIRECT_DIAGNOSTICS ' + JSON.stringify(redirect));
        throw new QualificationError('Cashfree sandbox checkout did not open. See the sanitized redirect diagnostics.');
      }

      const initial = await initialCheckout;
      guard(initial?.provider === 'CASHFREE' && initial.providerCheckoutMode === 'sandbox'
        && initial.orderNumber && initial.orderPublicId && initial.providerOrderId
        && initial.amountMinorUnits === 10000 && initial.currency === 'INR',
      'Expected one disposable INR 100 sandbox checkout.');
      await setStep('simulate_cashfree_failure');
      guard(await payWithTestBank(page, setStep, providerReturnUrl, true),
        'The sandbox did not offer the TEST Bank failure simulation.');
      // The hosted page may stay open to offer another attempt. Check the
      // authoritative order state before navigating away or allowing a retry.
      await setStep('verify_uncaptured_attempt');
      let failed = false;
      let lastFailureCheck;
      for (const delay of [4000, 8000]) {
        await page.waitForTimeout(delay);
        const res = await page.request.post(verifyUrl, {
          data: { providerOrderId: initial.providerOrderId }, maxRedirects: 0 });
        const body = res.status() === 200 ? await res.json() : null;
        guard(body?.orderPublicId === initial.orderPublicId && body.orderNumber === initial.orderNumber
          && ['PENDING', 'CANCELLED'].includes(body.status) && body.transactionId == null
          && Array.isArray(body.tickets) && !body.tickets.length && !hasCredentialFields(body),
        'The failed payment was not safely unconfirmed. Retry stopped.');
        if (body.status === 'CANCELLED') { failed = true; lastFailureCheck = Date.now(); break; }
      }
      guard(failed, 'Cashfree did not confirm a failed attempt. No retry submitted.');
      report.facts = { failedAttemptWithoutTicket: true };
      await setStep('recover_unpaid_order');
      await page.goto(STAGING_ORIGIN + '/recover', { waitUntil: 'load' });
      await page.locator('#orderNumber').fill(initial.orderNumber);
      await page.locator('#email').fill(inboxEmail);
      await page.getByRole('button', { name: /Recover tickets/i }).click();
      const resume = page.getByRole('button', { name: /Continue payment for this order/i });
      await resume.waitFor({ state: 'visible', timeout: 30000 });
      guard(await page.locator('.found a[href*="/ticket/"]').count() === 0,
        'Unpaid recovery exposed a ticket.');
      await setStep('resume_same_cashfree_order');
      const recovered = page.waitForResponse(response =>
        response.url() === STAGING_ORIGIN + '/api/v1/public/orders/recover-checkout'
        && response.request().method() === 'POST', {timeout: 25000})
        .then(response => response.json()).catch(() => null);
      await resume.click();
      const retry = await recovered;
      guard(retry && ['orderNumber','orderPublicId','providerOrderId','provider','providerCheckoutMode',
        'amountMinorUnits','currency'].every(key => retry[key] === initial[key]),
      'Retry did not retain the original sandbox order and payment details.');
      await page.waitForURL(url => url.protocol === 'https:' && sandboxCashfreeHost(url.hostname), {timeout: 60000});
      report.facts.retryPreservedOrder = true;

      await setStep('locate_cashfree_upi_controls');
      const upiInputSelectors = [
        'input[placeholder*="upi" i]',
        'input[placeholder*="vpa" i]',
        'input[placeholder*="virtual payment" i]',
        'input[aria-label*="upi" i]',
        'input[aria-label*="vpa" i]',
        'input[aria-label*="virtual payment" i]',
        'input[name*="upi" i]',
        'input[name*="vpa" i]',
        'input[id*="upi" i]',
        'input[id*="vpa" i]',
        'input[data-testid*="upi" i]',
        'input[autocomplete*="upi" i]',
        '[role="textbox"][aria-label*="upi" i]',
      ];
      const upiChoiceSelectors = [
        'text=/^UPI$/i', 'text=/^(enter |pay by |pay via )?UPI ID$/i',
        'button:has-text("UPI")',
        '[role="button"]:has-text("UPI")',
        '[role="tab"]:has-text("UPI")',
        'label:has-text("UPI")',
        'button[aria-label*="UPI" i]',
        '[role="button"][aria-label*="UPI" i]',
      ];

      // Cashfree hosted checkout can finish its redirect before its payment-method UI is
      // rendered. Poll rather than failing on a one-shot DOM sample. Search every currently
      // attached frame on each pass because the hosted checkout may add frames dynamically.
      let upiInput = await findVisibleInFrames(page, upiInputSelectors);
      if (!upiInput) {
        const upiChoice = await waitForVisibleInFrames(page, upiChoiceSelectors, 5000);
        if (upiChoice) {
          await setStep('select_cashfree_upi_method');
          try {
            await upiChoice.click({ timeout: 5000 });
          } catch {
            // Continue to check whether the provider exposed the entry control despite the click.
          }
        }
        upiInput = await waitForVisibleInFrames(page, upiInputSelectors, 5000);
        if (!upiInput) {
          const vpa = await findVisibleInFrames(page, [
            'text=/^(enter |use |pay by |pay via |pay using )?(new )?UPI ID$/i',
            'text=/^enter VPA$/i',
          ]);
          if (vpa) await vpa.click({ timeout: 4000 });
          upiInput = await waitForVisibleInFrames(page, upiInputSelectors, 10000);
        }
      }
      if (!upiInput && !await payWithTestBank(page, setStep, providerReturnUrl)) {
        // This report contains only frame hostnames and visible control metadata. It deliberately
        // excludes field values, cookies, URLs with query strings, response bodies and screenshots.
        report.cashfreeCheckoutDiagnostics = await cashfreeCheckoutDiagnostics(page);
        await saveReport();
        throw new QualificationError(
          'Cashfree sandbox did not expose a usable UPI ID or TEST Bank simulator. See sanitized control diagnostics.'
        );
      }
      if (upiInput) {
        await setStep('enter_cashfree_sandbox_upi');
        await upiInput.fill('testsuccess@gocash');

        await setStep('submit_cashfree_sandbox_payment');
        const verifyButton = await findVisibleInFrames(page, [
          'button:has-text("Verify")',
          'button:has-text("Verify & Pay")',
          'button:has-text("Verify and Pay")',
        ]);
        if (verifyButton) {
          await setStep('click_cashfree_upi_verify');
          await verifyButton.click();
          const earlyReturn = page.waitForURL((url) => providerReturnUrl(url), { timeout: 8000 })
            .then(() => true)
            .catch(() => false);
          if (!(await earlyReturn)) {
            const payButton = await findVisibleInFrames(page, [
              'button:has-text("Pay Now")',
              'button:has-text("Continue")',
              'button:has-text("Proceed")',
              'button:has-text("Pay")',
              'button:has-text("Confirm")',
            ]);
            guard(Boolean(payButton), 'Cashfree sandbox UPI verification completed without a visible payment action.');
            await setStep('click_cashfree_payment_action');
            await payButton.click();
          }
        } else {
          const payButton = await findVisibleInFrames(page, [
            'button:has-text("Pay Now")',
            'button:has-text("Continue")',
            'button:has-text("Proceed")',
            'button:has-text("Pay")',
            'button:has-text("Confirm")',
          ]);
          guard(Boolean(payButton), 'Cashfree sandbox checkout did not expose a supported payment action.');
          await setStep('click_cashfree_payment_action');
          await payButton.click();
        }

      }
      await setStep('wait_for_staging_payment_return');
      try {
        await page.waitForURL((url) => providerReturnUrl(url), { timeout: 120000 });
      } catch {
        throw new QualificationError('Cashfree sandbox did not return the customer to the payment result page after the test payment.');
      }
      await setStep('wait_for_server_payment_confirmation');
      try {
        await page.getByText('Payment confirmed', { exact: true }).waitFor({ state: 'visible', timeout: 90000 });
      } catch {
        throw new QualificationError('The server-side payment verification did not reach the customer-visible confirmed state.');
      }

      const orderChip = page.locator('.order-chip').filter({ hasText: 'neelaEvents order number' });
      const orderLabelVisible = await orderChip.isVisible().catch(() => false);
      const orderNumber = (await orderChip.locator('strong').innerText().catch(() => '')).trim();
      guard(orderLabelVisible && Boolean(orderNumber),
        'The confirmed payment result did not display a neelaEvents order number.');
      report.facts.orderNumberDisplayed = true;
      await markPass('sandbox_payment', 'Failed attempt issued no ticket. Recovery resumed the same order and a sandbox retry confirmed it.');
      await markPass('order_number_display', 'The confirmed payment result displays a non-empty neelaEvents order number.');

      activeCheck = 'replay_safety';
      await setStep('repeat_verification_and_check_replay_safety');
      const providerOrderId = new URL(page.url()).searchParams.get('order_id') || '';
      guard(Boolean(providerOrderId), 'The payment result did not retain a provider order reference for verification.');
      const original = await confirmation;
      guard(original && original.orderNumber === orderNumber && original.ticketId
        && original.orderId === initial.orderPublicId && providerOrderId === initial.providerOrderId,
        'The original session-bound verification did not return one ticket for the confirmed order.');

      const uiTicketHrefs = await page.locator('.ticket-row a[href*="/ticket/"]').evaluateAll((nodes) => nodes
        .map((node) => node.getAttribute('href') || '')
        .map((href) => {
          const match = href.match(/\/ticket\/([^/?#]+)/);
          return match ? match[1] : '';
        })
        .filter(Boolean));
      guard(uiTicketHrefs.length === 1 && uiTicketHrefs[0] === original.ticketId,
        'The confirmed result page and backend disagree about the single ticket issued.');

      const uiTransactionChip = page.locator('.order-chip').filter({ hasText: 'PAYMENT TRANSACTION ID' });
      const displayedTransactionId = (await uiTransactionChip.locator('strong').innerText().catch(() => '')).trim();
      const verifiedTransactionId = String(original.transactionId || '').trim();
      guard(Boolean(displayedTransactionId) && Boolean(verifiedTransactionId)
        && displayedTransactionId === verifiedTransactionId,
      'The customer-visible transaction reference did not match server verification.');
      report.facts.transactionIdDisplayedAndMatched = true;
      await markPass('transaction_id_display', 'The displayed transaction ID matches the session-bound response.');

      async function assertStatusOnly(request) {
        const response = await request.post(verifyUrl, { data: { providerOrderId } });
        guard(response.status() === 200, 'Post-confirmation replay returned an unexpected HTTP status.');
        const body = await response.json().catch(() => null);
        guard(body && ['CONFIRMED', 'COMPLETED'].includes(body.status)
          && body.orderNumber === orderNumber
          && Array.isArray(body.tickets) && body.tickets.length === 0
          && body.transactionId == null && !hasCredentialFields(body),
        'Replay changed the order or exposed private payment or ticket data.');
      }
      // Allow a fresh verification window after the deliberately failed attempt.
      // The real rate limit is five per order, including browser redirects.
      const remainingWindow = 62000 - (Date.now() - lastFailureCheck);
      if (remainingWindow > 0) await page.waitForTimeout(remainingWindow);
      await assertStatusOnly(page.request);
      await assertStatusOnly(page.request);
      const anonymousContext = await browser.newContext({ baseURL: STAGING_ORIGIN });
      try {
        await assertStatusOnly(anonymousContext.request);
      } finally {
        await anonymousContext.close().catch(() => {});
      }
      await markPass('replay_safety', 'Two browser retries after cookie clearance and one anonymous replay returned the same order status without credentials.');

      activeCheck = 'exactly_one_ticket';
      await setStep('verify_exactly_one_ticket_in_admin');
      const adminBearer = String(process.env.E2E_ADMIN_BEARER || '').replace(/^Bearer\s+/i, '').trim();
      adminContext = await browser.newContext({ baseURL: STAGING_ORIGIN });
      const adminResponse = await adminContext.request.get(
        STAGING_ORIGIN + '/api/v1/admin/events/' + encodeURIComponent(process.env.E2E_EVENT_ID)
          + '/orders?q=' + encodeURIComponent(orderNumber) + '&page=0&size=50',
        { headers: { Authorization: 'Bearer ' + adminBearer } },
      );
      guard(adminResponse.status() === 200, 'The staging admin order query could not verify issued ticket count.');
      let adminOrdersBody;
      try { adminOrdersBody = await adminResponse.json(); } catch { throw new QualificationError('The staging admin order query returned invalid JSON.'); }
      const orderRows = Array.isArray(adminOrdersBody.items) ? adminOrdersBody.items
        : Array.isArray(adminOrdersBody.rows) ? adminOrdersBody.rows : [];
      const matchingOrders = orderRows.filter((item) => item && item.orderNumber === orderNumber);
      guard(matchingOrders.length === 1 && Number(matchingOrders[0].ticketCount) === 1
        && ['CONFIRMED', 'COMPLETED'].includes(String(matchingOrders[0].status || '').toUpperCase())
        && ['CAPTURED', 'COMPLETED'].includes(String(matchingOrders[0].paymentStatus || '').toUpperCase()),
      'The server-side order/payment records do not confirm payment with exactly one issued ticket.');
      report.facts.issuedTicketCount = 1;
      await markPass('exactly_one_ticket', 'Customer result and authenticated admin order records both show exactly one issued ticket.');

      activeCheck = 'ticket_email_references';
      await setStep('verify_ticket_email_references');
      const mail = await mailSlurpRequest(
        mailApiKey,
        'GET',
        '/waitForLatestEmail?inboxId=' + encodeURIComponent(inboxId) + '&timeout=180000&unreadOnly=true',
        undefined,
        210000,
      );
      let emailDetails = mail;
      const mailBody = [mail.body, mail.bodyExcerpt, mail.textBody, mail.htmlBody].filter(Boolean).join('\n');
      if (!mailBody.includes(orderNumber)) {
        const emailId = String(mail.id || mail.emailId || '');
        guard(Boolean(emailId), 'The received ticket email had no body or retrievable message reference.');
        emailDetails = await mailSlurpRequest(mailApiKey, 'GET', '/emails/' + encodeURIComponent(emailId), undefined);
      }
      const completeMailBody = [
        emailDetails.body, emailDetails.bodyExcerpt, emailDetails.textBody, emailDetails.htmlBody,
      ].filter(Boolean).join('\n');
      guard(completeMailBody.includes(orderNumber) && completeMailBody.includes(verifiedTransactionId),
        'The received ticket email did not contain both the order number and verified provider transaction ID.');
      report.facts.ticketEmailReferencesPresent = true;
      await markPass('ticket_email_references', 'A real received ticket email contains both verified customer payment references.');

      activeCheck = 'same_email_recovery';
      await setStep('verify_same_email_recovery');
      await page.goto(STAGING_ORIGIN + '/recover', { waitUntil: 'domcontentloaded' });
      await page.locator('#orderNumber').fill(orderNumber);
      await page.locator('#email').fill(inboxEmail);
      await page.getByRole('button', { name: /Recover tickets/i }).click();
      try {
        await page.locator('.found').waitFor({ state: 'visible', timeout: 30000 });
      } catch {
        throw new QualificationError('Ticket recovery did not return a result when using the original checkout email.');
      }
      const recoveryText = await page.locator('.found').innerText().catch(() => '');
      const recoveryTicketHrefs = await page.locator('.found a[href*="/ticket/"]').evaluateAll((nodes) => nodes
        .map((node) => node.getAttribute('href') || '')
        .map((href) => {
          const match = href.match(/\/ticket\/([^/?#]+)/);
          return match ? match[1] : '';
        })
        .filter(Boolean));
      guard(recoveryText.includes(orderNumber) && recoveryText.includes(verifiedTransactionId)
        && recoveryTicketHrefs.length === 1 && recoveryTicketHrefs[0] === original.ticketId,
      'Ticket recovery with the checkout email did not return the same order, transaction reference and single ticket.');
      await markPass('same_email_recovery', 'Recovery using the exact checkout email returns the same order, transaction ID and ticket.');

      activeCheck = 'ledger_reconciliation';
      await setStep('verify_ledger_reconciliation');
      const ledgerResponse = await adminContext.request.get(
        STAGING_ORIGIN + '/api/v1/finance/ledger?q=' + encodeURIComponent(orderNumber)
          + '&entryType=SALE&page=0&size=100',
        { headers: { Authorization: 'Bearer ' + adminBearer } },
      );
      guard(ledgerResponse.status() === 200, 'The authenticated staging ledger query returned an unexpected HTTP status.');
      let ledgerBody;
      try { ledgerBody = await ledgerResponse.json(); } catch { throw new QualificationError('The staging ledger query returned invalid JSON.'); }
      const ledgerRows = Array.isArray(ledgerBody.items) ? ledgerBody.items : [];
      const matchingSales = ledgerRows.filter((item) => item && item.orderNumber === orderNumber && item.entryType === 'SALE');
      guard(matchingSales.length === 1
        && Number(matchingSales[0].amountMinor) === 10000
        && String(matchingSales[0].currency || '').toUpperCase() === 'INR',
      'The ledger does not contain exactly one INR 100.00 SALE record for the confirmed order.');
      report.facts.saleLedgerCount = 1;
      report.facts.ledgerAmountMatched = true;
      await setStep('check_disposable_refund_scope');
      const headers = { Authorization: 'Bearer ' + adminBearer };
      const safety = await adminContext.request.get(STAGING_ORIGIN + '/api/v1/admin/qualification/payment-safety',
        { headers, maxRedirects: 0 });
      const modes = safety.status() === 200 ? await safety.json() : null;
      const sale = matchingSales[0];
      const order = matchingOrders[0];
      guard(modes?.environment === 'staging' && modes.safeForE2E === true
        && modes.cashfreeMode === 'sandbox' && modes.defaultProvider === 'CASHFREE',
      'Sandbox mode could not be reconfirmed. No refund submitted.');
      guard(original.orderId && order.orderId === original.orderId
        && order.customerEmail?.toLowerCase() === inboxEmail.toLowerCase()
        && order.totalMinorUnits === 10000 && order.currency === 'INR'
        && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(sale.paymentId),
      'The disposable order could not be matched to its payment. No refund submitted.');
      await setStep('submit_one_cashfree_sandbox_refund');
      const refundResponse = await adminContext.request.post(
        STAGING_ORIGIN + '/api/v1/admin/payments/' + sale.paymentId + '/refund',
        { headers, params: { reason: 'Disposable staging qualification' }, maxRedirects: 0, maxRetries: 0 });
      guard(refundResponse.status() === 200, 'The staging refund endpoint did not accept the sandbox refund.');
      const refund = await refundResponse.json();
      guard(refund.paymentId === sale.paymentId && refund.amountMinor === 10000
        && ['PROCESSING', 'COMPLETED'].includes(refund.status),
      'The sandbox refund returned an unexpected status, payment or amount.');
      await setStep('verify_cashfree_refund_ledger');
      // Poll only reads. Never resubmit if a provider callback is delayed.
      const deadline = Date.now() + 180000;
      let balanced = false;
      do {
        const result = await adminContext.request.get(STAGING_ORIGIN + '/api/v1/finance/ledger',
          { headers, params: { q: orderNumber, page: 0, size: 100 }, maxRedirects: 0 });
        guard(result.status() === 200, 'Could not read the post-refund ledger.');
        const ledger = await result.json();
        const rows = ledger.items.filter(row => row.orderNumber === orderNumber);
        guard(rows.length <= 2 && rows.every(row => row.paymentId === sale.paymentId && row.currency === 'INR'),
          'Duplicate or unrelated entries were found during refund reconciliation.');
        if (rows.length === 2) {
          balanced = rows.some(row => row.entryType === 'SALE' && row.amountMinor === 10000)
            && rows.some(row => row.entryType === 'REFUND' && row.amountMinor === -10000 && row.refundId);
          break;
        }
        await page.waitForTimeout(5000);
      } while (Date.now() < deadline);
      guard(balanced, 'A single matching INR 100.00 refund did not reconcile within three minutes.');
      report.facts.refundLedgerCount = 1;
      await markPass('ledger_reconciliation', 'One INR 100.00 sale and one matching sandbox refund balance to zero.');
      report.lastCompletedStep = activeStep;
      report.currentStep = null;
      report.currentStepStartedAtUtc = null;
      console.log('[payment-qualification] STEP_COMPLETE ' + activeStep);
      await saveReport();
    } catch (error) {
      flowFailed = true;
      const timeoutLike = Boolean(error && (error.name === 'TimeoutError'
        || /timeout of \d+ms exceeded|timed out/i.test(String(error.message || ''))));
      const safeMessage = error instanceof QualificationError
        ? error.message
        : timeoutLike
          ? 'Browser/test timeout during qualification step: ' + (activeStep || 'unknown') + '.'
          : 'Unexpected error during qualification step: ' + (activeStep || 'unknown') + '; sensitive diagnostics suppressed.';
      markActiveFailure(safeMessage);
      report.blockers.push(safeMessage);
      report.testStatus = 'FAIL';
    } finally {
      if (adminContext) await adminContext.close().catch(() => {});
      if (inboxId) {
        try {
          await mailSlurpRequest(
            String(process.env.E2E_MAILSLURP_API_KEY || ''),
            'DELETE',
            '/inboxes/' + encodeURIComponent(inboxId),
            undefined,
          );
          mailboxCleanupStatus = 'PASS';
        } catch {
          mailboxCleanupStatus = 'FAIL';
          report.blockers.push('The temporary qualification inbox could not be deleted.');
          flowFailed = true;
          report.testStatus = 'FAIL';
        }
      } else {
        mailboxCleanupStatus = 'NOT_REQUIRED';
      }
      if (!flowFailed && checks.every((item) => item.status === 'PASS')) report.testStatus = 'PASS';
      else if (report.testStatus !== 'FAIL') report.testStatus = 'FAIL';
      await saveReport();
    }

    if (flowFailed || report.testStatus !== 'PASS') {
      throw new Error('Automated staging payment-flow qualification failed. Review the sanitized payment-flow result artifact.');
    }
  });
});
