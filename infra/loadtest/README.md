# Enterprise load testing

These tests are intended for a staging environment or a dedicated load-test event. Never use a live payment event for checkout load. The checkout scripts are explicitly blocked against `events.neelastack.com` unless an override is supplied.

## Profiles

- `catalog.js`: public discovery reads (three HTTP requests per iteration by default; peak is capped at about 51 HTTP requests/second).
- `public-event.js`: high-volume single-event public detail reads.
- `thousands.js`: controlled 1,000-concurrent-user public-read qualification profile; staging/dedicated load-test only.
- `checkout.js`: provider-order provisioning under controlled, disposable inventory.
- `checkout-idempotency.js`: repeated concurrent requests using the same idempotency key; validates deterministic duplicate handling.
- `checkin.js`: requires exactly one admission per fresh QR credential. Subsequent scans must report ALREADY_USED. Automatic provisioning rotates four distinct codes and measures repeated scans.
- `ticket-pdf.js`: authenticated ticket PDF generation/download pressure.
- `operations.js`: authenticated event operations, admin health and finance reads.

The catalog scenario emits three HTTP requests per iteration by default, so its peak is 17 iterations/second (about 51 HTTP requests/second), not 50 iterations/second. Its strict latency SLO remains p95 under 500 ms and p99 under 1,000 ms. This keeps the documented 50-RPS target honest instead of accidentally tripling the intended load. The suite intentionally uses scenario-specific arrival rates for rate-limited routes. PDF downloads default to 15 RPS (hard maximum 18 RPS); operations defaults to 4 iterations/second because each iteration emits five API requests, four of which count against the shared per-client 20 RPS edge limiter. The generic `RATE=50` applies only to the public catalog/event/SEO profiles and is never reused for PDF or operations. A 429 remains a test failure for these functional service profiles.
- `seo.js`: robots and sitemap availability.

### Checking the shared staging VM

In Staging Load Test, select `staging-review` for a read-only check. The job checks the public
policy pages, counts privileged accounts without MFA enrollment and checks whether two admins
have enrolled. It compares 30 GET and 30 synthetic POST requests per path on the VM via
loopback and the public staging hostname. No scanner identities or tickets enter this comparison.
The same job connects as the dedicated staging finance reader. It verifies the role and runs
the financial invariants inside a read-only transaction. The report counts failed attempts
separately from distinct payments on hold. Any missing check or hard violation fails the job.
The INFO counts split old pending payments by order state in the same database snapshot.
Closed orders are separated by whether a provider order reference exists. Provider, payment
reference, reconciliation, sale and ticket counts overlap these groups. Multiple tickets count
once per checkout. A closed reservation or missing local reference cannot prove that a payment
failed. Keep the original warnings and investigate against the provider before taking action.
Review warnings alongside the provider statement. Production still requires signed evidence,
a recovery drill and the relevant reviews.

For standalone `thousands.js`, the runner now checks all five container health states,
at least 2 GiB available memory and 4 GiB of free root disk, CPU below 65% and one-minute
load per core below 0.8 before starting. During the ramp it stops its own k6 container on a
failed probe, a lost host connection, CPU at or above 85%, load per core at or above 1.1,
low memory or disk, or an unhealthy staging service. Only a SHA-pinned k6 image may run.
This wrapper applies to the standalone scenario. Suite jobs retain their own orchestration.
The 1% request failure and 800/1500 ms p95/p99 targets still apply. Severe errors or
latency stop the test early. A stopped run cannot count as qualification.

### Verifying gate admission

The automated scanner run rotates four distinct credentials from the same disposable order.
A fifth ticket stays separate for PDF tests. Each code must produce exactly one admission.
The full run still needs p95 below 500 ms and p99 below 1,000 ms. The summary also separates
first use and repeat durations and counts scans at or above 500 ms. Four admissions are a
functional check. Measure a large crowd separately on the venue network.

### Reading a failed scanner test

When a standalone `checkin.js` run fails after writing its summary, the same GitHub runner
compares GET and POST timings on the staging `/edge-health` route. NGINX answers directly.
The comparison alternates the two methods at two total requests per second for one minute,
with a synthetic POST body and no ticket or staff data. It writes `checkin-edge.json` separately.
The original test stays failed and its thresholds and request counts stay unchanged.

Compare `edge_post_waiting` and `edge_get_waiting` with `http_req_waiting` from `checkin.json`
and the server's `SCAN_ORIGIN_TIMINGS`. A slow health response shows that the delay can
occur without the check-in handler. These are consecutive samples. They cannot identify
a particular network hop or establish response times at the venue.

## Suggested qualification stages

1. Baseline: 5–10 RPS for 5 minutes.
2. Sustained catalog: 50 RPS for 10 minutes.
3. Burst catalog: 100–250 RPS for 2 minutes, depending on VM/DB sizing.
4. Checkout: ramp from 1 → 5 → 10 RPS only on a disposable staging event/provider setup; 5xx is a hard failure.
5. Scanner: start at 2 scans/sec (below the default 240/minute per-client application limiter), then repeat with multiple source clients or a dedicated staging rate-limit profile for 10 → 25 → 50 scans/sec.
6. Idempotency: one initial checkout and four retries using one key. Every retry must return the same application and provider order IDs. Allow five requests in the email rate limit window.
7. Ticket PDF: exercise authenticated PDF generation separately because PDF rendering is CPU-bound.
8. Thousands-user qualification: run `thousands.js` only against staging/a dedicated public event; it models approximately one public read/second per active virtual user, validates concurrency/latency, and does not create payment/orders.
9. Operations: exercise cursor-paginated tickets/orders, dashboard/health and finance views.
10. Recovery: inject provider timeout/5xx, then verify no duplicate orders and that reconciliation converges.

During the runs, record NGINX request saturation, p50/p95/p99 latency, HTTP 5xx, PostgreSQL active connections/lock waits, Redis memory/latency, JVM heap/GC, reservation backlog, provider recovery backlog, mail backlog, and CPU/memory.

The qualification gate should require server 5xx < 1%, p95 under the scenario threshold, no oversell, no duplicate ticket issuance, no duplicate refund, no stuck recovery backlog after the run, and no data-integrity violation. Expected business 409/429 responses must be measured separately from server failures rather than being used to hide 5xx rates.

## Automatic staging qualification (recommended)

GitHub Actions `Staging Load Test` and `Enterprise Release Qualification` call
`node ./infra/loadtest/auto-runner.cjs`. It reuses `E2E_STAGING_PROVISIONING_CONFIG`, creates a new
`loadtest-<run-id>` event with large disposable inventory, generates every required ticket/staff/admin
credential and QR token, maps them into k6 without saving them as secrets, runs the selected scenario,
checks database invariants over the existing pinned SSH connection, then cancels the event and
_deactivates_ the generated team accounts. No `LOADTEST_*` fixture secrets or DB URL are needed.

The protected `staging` environment must already contain `E2E_STAGING_PROVISIONING_CONFIG` and the
existing `STAGING_DEPLOY_HOST`, `STAGING_DEPLOY_SSH_KEY`, `STAGING_DEPLOY_KNOWN_HOSTS` secrets. Do not
pass `STAGING_ENV_FILE` or database credentials to the workflow. The backend's payment-safety
preflight must independently confirm test/sandbox mode before any fixture is created.

Public-only scenarios (`catalog.js`, `burst.js`, `seo.js`, `thousands.js`) can run without fixture
provisioning. `burst.js` uses the featured endpoint if no `EVENT_SLUG` is supplied. Stateful tests
provision fixtures automatically.

## Post-run integrity verification

For every stateful automated scenario, the wrapper queries consistency inside `lakhdatar-staging-postgres`
using the existing pinned SSH connection and the generated event UUID. It does so even if k6 reports an
SLO failure and runs before fixture cleanup. The SQL verifier fails on inventory/capacity violations,
ticket/order mismatches, ticket orphans/event mismatches, expired held reservations left behind, duplicate
provider-order references, confirmed orders with missing tickets, or captured payments without issued tickets.

Local/dev runs may still use `DATABASE_URL=... LOADTEST_EVENT_ID=... bash ./infra/loadtest/verify-invariants.sh`;
GitHub Actions intentionally do not provide a database URL or DB password to the runner.

## Enterprise staging gate

The `enterprise-gate` scenario automatically provisions fixture IDs and credentials; it fails closed if
the provisioner does not supply a required field, and reports the missing field names without exposing
credential values. The orchestration verifies database invariants and requires teardown to succeed.
Never point this gate at the live site or enable production checkout load.

## Enterprise hot-sale qualification

Use a dedicated staging event and payment-provider sandbox. Never point this test at production.

```bash
ENABLE_ENTERPRISE_CHECKOUT_LOAD=true \
CHECKOUT_TARGET_RATE=100 \
BASE_URL=https://staging.example.com \
EVENT_ID=<staging-event-id> \
TICKET_TYPE_ID=<staging-ticket-type-id> \
./infra/loadtest/run-suite.sh
```

This exercises the expensive checkout path at a configurable arrival rate and accepts only explicit
business/overload responses (`200/201/409/429/503`) as contract-valid. A `503` must be caused by
intentional capacity protection or provider degradation, not hidden server errors; inspect the exported
k6 report and application metrics before certifying a release.

Run `python3 infra/loadtest/test-load-outcomes.py` from the repository root with k6 2.2.0 on PATH to exercise the scanner and retry scenarios against a local mock. This validates threshold behavior only. Run staging workflows one at a time because each uses the shared staging environment.
