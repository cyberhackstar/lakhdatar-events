#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
node --input-type=module --check < infra/loadtest/checkin-edge.js
node --input-type=module <<'NODE'
import assert from 'node:assert/strict';
import fs from 'node:fs';
const k6 = fs.readFileSync('infra/loadtest/checkin.js', 'utf8');
const manifest = JSON.parse(fs.readFileSync('infra/loadtest/k6-thresholds.json', 'utf8'));
const ci = fs.readFileSync('.github/workflows/ci.yml', 'utf8');
const load = fs.readFileSync('.github/workflows/load-test.yml', 'utf8');
const nginx = fs.readFileSync('edge/nginx.conf', 'utf8');
const route = nginx.split('location = /api/v1/checkin/scan {')[1].split('\n    }')[0];
for (const rule of ['if ($is_monitor_host = 1) { return 404; }', 'limit_req zone=public_api burst=40 nodelay;',
                    'proxy_pass http://backend_upstream;', 'proxy_buffering on;', 'proxy_cache off;', 'proxy_next_upstream off;']) {
  assert.ok(route.includes(rule), rule);
}
assert.ok(k6.includes('redirects: 0'));
assert.ok(k6.includes('checkin_first_use') && k6.includes('checkin_repeat'));
const edge = fs.readFileSync('infra/loadtest/checkin-edge.js', 'utf8');
assert.ok(load.includes("failure() && !cancelled() && inputs.test == 'checkin.js' && hashFiles('loadtest-results/checkin.json') != ''"));
assert.ok(load.includes('--summary-export=/results/checkin-edge.json'));
assert.ok(edge.includes("const url = 'https://staging-events.neelastack.com/edge-health';"));
assert.match(edge, /redirects: 0/);
assert.doesNotMatch(edge, /__ENV|Authorization|Bearer|qrToken|\/api\//i);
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
