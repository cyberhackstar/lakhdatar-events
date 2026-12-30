'use strict';
const assert = require('node:assert/strict');

// Use the disposable fixture only. Keep request bodies and QR credentials out of traces.
async function raceAdmissions(baseUrl, env) {
  assert.ok(baseUrl === "https://staging-events.neelastack.com" || /^http:\/\/127\.0\.0\.1:\d+$/.test(baseUrl), "Staging or loopback only");
  const tokens = [env.E2E_QR_TOKEN, ...JSON.parse(env.E2E_RACE_CODES || '[]')];
  assert.ok(tokens.length === 4 && tokens.every(Boolean) && new Set(tokens).size === 4,
    'Four distinct disposable QR credentials are required');
  const context = { eventId: env.E2E_EVENT_ID, gate: env.E2E_GATE };
  const headers = { Authorization: 'Bearer ' + env.E2E_STAFF_BEARER.replace(/^Bearer /i, ''), 'Content-Type': 'application/json' };
  async function post(path, data) {
    const response = await fetch(new URL('/api/v1/checkin/' + path, baseUrl), {
      method: 'POST', headers, body: JSON.stringify(data), redirect: 'error', signal: AbortSignal.timeout(12000),
    });
    assert.equal(response.status, 200, 'Unexpected gate HTTP status');
    return response.json();
  }
  const before = await post('attendance', context);
  assert.equal(before.admitted, 0);
  const scan = qrToken => post('scan', { ...context, qrToken });
  const start = performance.now();
  const batches = await Promise.all(tokens.map(async token => {
    const results = await Promise.all(Array.from({ length: 3 }, () => scan(token)));
    return results;
  }));
  const elapsed = Math.round(performance.now() - start);
  const positions = new Set();
  for (const results of batches) {
    assert.equal(results.filter(r => r.result === 'ACCEPTED').length, 1);
    assert.equal(results.filter(r => r.result === 'ALREADY_USED').length, 2);
    const accepted = results.find(r => r.result === 'ACCEPTED');
    assert.ok(accepted.ticketPosition >= 1 && accepted.ticketPosition <= accepted.orderTicketCount);
    positions.add(accepted.ticketPosition);
  }
  assert.equal(positions.size, tokens.length);
  const repeats = await Promise.all(tokens.map(scan));
  assert.ok(repeats.every(r => r.result === 'ALREADY_USED'));
  const after = await post('attendance', context);
  assert.equal(after.admitted, tokens.length);
  assert.equal(after.conflicts, 0);
  assert.equal(after.gates.find(g => g.gate === context.gate)?.accepted, tokens.length);
  return { concurrent: 12, admitted: after.admitted, duplicates: 8, replays: repeats.length, burstMs: elapsed };
}

module.exports = { raceAdmissions };
