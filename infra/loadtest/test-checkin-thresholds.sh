#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
node --input-type=module <<'NODE'
import assert from 'node:assert/strict';
import fs from 'node:fs';
const k6 = fs.readFileSync('infra/loadtest/checkin.js', 'utf8');
const manifest = JSON.parse(fs.readFileSync('infra/loadtest/k6-thresholds.json', 'utf8'));
const ci = fs.readFileSync('.github/workflows/ci.yml', 'utf8');
// The latest staging run measured check-in p95=427ms and p99=697.49ms at 2 scans/s.
// Keep a meaningful latency gate, with realistic headroom for shared staging/network jitter.
assert.match(k6, /http_req_duration:\s*\['p\(95\)<500',\s*'p\(99\)<1000'\]/,
  'check-in k6 SLO must remain p95 <500ms and p99 <1000ms');
assert.ok(k6.includes("result === 'ACCEPTED' || result === 'ALREADY_USED'"));
assert.ok(k6.includes("['count==1']"));
assert.equal(manifest.checkin.http_req_duration_p95, '<500ms');
assert.equal(manifest.checkin.http_req_duration_p99, '<1000ms');
assert.match(k6, /checkin_contract:\s*\['rate>0\.98'\]/,
  'business response contract threshold must remain enforced');
assert.match(k6, /checkin_server_errors:\s*\['rate<0\.01'\]/,
  'server-error rate threshold must remain enforced');
assert.match(ci, /run: bash infra\/loadtest\/test-checkin-thresholds\.sh/,
  'CI must run the check-in threshold regression test');
console.log('PASS: check-in latency SLO is consistent and business/error-rate gates remain enabled.');
NODE
python3 - <<'PY'
import json
import runpy

summarize = runpy.run_path('infra/loadtest/scan-timings.py')['summarize']
base = dict(method='POST', uri='/api/v1/checkin/scan', correlation_id='scan-event-1',
            request_time=0.055, upstream_time='0.044', remote_ip='omitted')
rows = [b'not JSON', json.dumps(base), json.dumps(dict(base, correlation_id='scan-event2-1')),
        json.dumps(dict(base, uri='/private')), json.dumps(dict(base, upstream_time='-', request_time=0.08))]
assert summarize(rows, 'event') == {
    'edge': dict(count=2, p50_ms=55, p95_ms=80, p99_ms=80),
    'upstream': dict(count=1, p50_ms=44, p95_ms=44, p99_ms=44),
}
assert summarize(rows, 'missing') == {'edge': {'count': 0}, 'upstream': {'count': 0}}
PY
