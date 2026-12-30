"""Run on the staging host. Never return row contents, identifiers or log lines."""
import json
import re
import subprocess
import sys
from collections import Counter

# One read-only query for the disposable payment. Keep the correlation keys on the VM.
QUERY = """
BEGIN READ ONLY;
SET LOCAL statement_timeout = '5s';
SELECT json_build_object(
    'payment', p.provider_payment_id, 'order', p.provider_order_id,
    'attempts', r.attempt_count, 'manual', r.manual_review_required,
    'linked', r.provider_refund_id IS NOT NULL, 'receipt', r.provider_receipt IS NOT NULL,
    'due', r.next_attempt_at <= now(), 'error', r.last_error,
    'retryInSeconds', CASE WHEN r.status IN ('REQUESTED','PROCESSING') AND NOT r.manual_review_required
        THEN greatest(0, ceil(extract(epoch from r.next_attempt_at - now()))) END,
    'events', (SELECT count(*) FROM payment_webhook_events w
               WHERE w.provider = 'RAZORPAY' AND w.event_type LIKE 'refund.%'
                 AND w.received_at >= o.created_at
                 AND w.payload #>> '{payload,refund,entity,payment_id}' = p.provider_payment_id))
FROM events e JOIN orders o ON o.event_id = e.id
JOIN payments p ON p.order_id = o.id JOIN refunds r ON r.payment_id = p.id
WHERE current_database() = 'lakhdatar_staging'
  AND e.slug = 'rzptest-' || :'run' AND e.name = 'Enterprise E2E ' || :'run'
  AND p.provider = 'RAZORPAY' AND p.currency = 'INR'
  AND p.amount_minor = 10000 AND r.amount_minor = 10000
  AND o.created_at > now() - interval '24 hours'
LIMIT 2;
ROLLBACK;
"""

ERRORS = (
    ('razorpay refund requires review', 'provider_rejected'),
    ('payment provider is temporarily unavailable', 'provider_unavailable'),
    ('razorpay refund response', 'invalid_response'),
    ('razorpay resource was not found', 'missing_resource'),
    ('provider payment is not yet captured', 'capture_pending'),
    ('refund totals have not reconciled', 'history_mismatch'),
    ('linked refund was absent', 'missing_refund'),
    ('circuit', 'circuit_open'),
    ('maximum automatic', 'retry_limit'),
    ('constraint', 'db_constraint'),
    ('deadlock', 'db_deadlock'),
    ('could not execute', 'db_write'),
    ('timeout', 'timeout'),
)


def summarize(row, lines):
    error = (row.get('error') or '').lower()
    category = next((label for pattern, label in ERRORS if pattern in error),
                    'other' if error else 'none')
    report = {k: row[k] for k in ('attempts', 'manual', 'linked', 'receipt', 'due', 'events')}
    report['error'] = category
    report['retryInSeconds'] = row.get('retryInSeconds')
    paths = {
        f"/payments/{row['payment']}/refund": 'submit',
        f"/payments/{row['payment']}/refunds": 'history',
        f"/orders/{row['order']}/payments": 'payment_lookup',
    }
    counts = Counter()
    for line in lines:
        try:
            entry = json.loads(line)
            provider = entry.get('provider', {})
            op = paths.get(entry.get('provider.path') or provider.get('path'))
            if op and entry.get('message') in ('payment.provider.http.failed',
                                               'payment.provider.http.not_found'):
                code = entry.get('http.status_code') or entry.get('http', {}).get('status_code')
                code = int(code)
                if 400 <= code <= 599:
                    counts[f'{op}_{code}'] += 1
        except (ValueError, TypeError, AttributeError, OverflowError):
            continue
    report['httpFailures'] = dict(counts)
    return report


def inspect(run):
    if not re.fullmatch(r'[1-9][0-9]{0,18}-[1-9][0-9]{0,5}', run):
        raise ValueError()
    result = subprocess.run(
        ['docker', 'exec', '-i', 'lakhdatar-staging-postgres', 'psql', '-XqAtw',
         '-U', 'lakhdatar', '-d', 'lakhdatar_staging', '-v', 'ON_ERROR_STOP=1', '-v', 'run=' + run],
        input=QUERY, text=True, capture_output=True, timeout=12, check=True)
    # Reject missing or ambiguous results before inspecting any logs.
    row = json.loads(result.stdout)
    if not re.fullmatch(r'pay_[a-zA-Z0-9]+', row['payment']) or not re.fullmatch(
            r'order_[a-zA-Z0-9]+', row['order']):
        raise ValueError()
    with subprocess.Popen(['docker', 'logs', '--since', '2h', '--tail', '30000',
                           'lakhdatar-staging-backend'], stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT) as logs:
        report = summarize(row, logs.stdout)
        if logs.wait() != 0:
            report['httpFailures'] = None
    return report


if __name__ == '__main__':
    try:
        print('RZ_RECOVERY', json.dumps(inspect(sys.argv[1])))
    except Exception:
        sys.exit('No unambiguous recent staging refund or diagnostics unavailable.')
