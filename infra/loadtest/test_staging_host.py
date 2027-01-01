import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch, MagicMock

from staging_host import acceptable, compare, readiness

ROOT = Path(__file__).resolve().parents[2]
GOOD = dict(healthy=True, availableMiB=4096, freeGiB=15, cpu=10, loadPerCore=0.4)


class GuardTests(unittest.TestCase):
    def test_finance_is_read_only_and_rejects_missing_or_untrusted_rows(self):
        import runpy
        import re
        finance = runpy.run_path(str(ROOT / 'infra/loadtest/staging-finance.py'))
        sql = finance['GUARD']
        self.assertIn('BEGIN READ ONLY', sql)
        self.assertIn('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ', sql)
        self.assertIn("current_user='readiness_readonly'", sql)
        self.assertIn("current_database()='lakhdatar_staging'", sql)
        self.assertIn('has_table_privilege', sql)
        rules = finance['RULES'].read_text()
        checks = re.findall(r"'([a-z_]+)'(?: AS check_name)?,\s*'(FAIL|WARN|INFO)'", rules + finance['FINISH'])
        rows = ['role_ok'] + [f'{name}|{severity}|0' for name, severity in checks]
        def report(lines):
            return finance['summary'](rules, '\n'.join(lines))
        results = report(rows)
        self.assertEqual(len(results['FAIL']), 10)
        self.assertEqual(results['WARN']['distinct_held_payments'], 0)
        changed = [x.replace('distinct_held_payments|WARN|0', 'distinct_held_payments|WARN|1')
                    .replace('refunds_needing_manual_review|WARN|0', 'refunds_needing_manual_review|WARN|2')
                   for x in rows]
        self.assertEqual(report(changed)['WARN']['distinct_held_payments'], 1)
        for field in ['closed_with_ref', 'has_ticket', 'distinct_stale_refund_payments',
                      'stale_pending_payments', 'distinct_held_payments']:
            with self.assertRaises(ValueError):
                report([x[:-1]+'1' if x.startswith(field+'|') else x for x in rows])
        for invalid in [[], ['unsafe_role'], rows[1:], rows[:-1], rows+[rows[2]], rows[:-1]+[rows[1]],
                        rows[:-1]+['unexpected|WARN|1'], rows[:-1]+['distinct_held_payments|WARN|private']]:
            with self.assertRaises(ValueError):
                report(invalid)

    def test_stale_payment_buckets_count_each_checkout_once(self):
        import runpy
        import sqlite3
        from contextlib import closing
        finance = runpy.run_path(str(ROOT / 'infra/loadtest/staging-finance.py'))
        # Use integer hours for the local fixture. Only the PostgreSQL clock expression changes.
        query = finance['BREAKDOWN'].replace('now() - make_interval(hours => :stale_hours)', '100 - 24')
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("""
              CREATE TABLE orders(id, status);
              CREATE TABLE payments(id, order_id, provider, provider_order_id, provider_payment_id,
                                    last_reconciled_at, status, created_at);
              CREATE TABLE tickets(order_id);
              CREATE TABLE financial_ledger_entries(payment_id,entry_type);
              CREATE TABLE refunds(payment_id,status,created_at);
              INSERT INTO orders VALUES (1,'EXPIRED'),(2,'CANCELLED'),(3,'AWAITING_PAYMENT'),(4,'CONFIRMED');
              INSERT INTO payments VALUES
                (1,1,'CASHFREE',NULL,NULL,NULL,'CREATED',75),
                (2,2,'RAZORPAY','order',NULL,80,'PENDING',70),
                (3,3,'CASHFREE','order',NULL,80,'PAYMENT_INITIATED',70),
                (4,4,'RAZORPAY','order','payment',80,'PENDING',70),
                (5,5,'CASHFREE',NULL,NULL,NULL,'CREATED',70),
                (6,3,'CASHFREE',NULL,NULL,NULL,'PENDING',76),
                (7,3,'CASHFREE',NULL,NULL,NULL,'COMPLETED',70);
              INSERT INTO tickets VALUES (4),(4),(6);
              INSERT INTO financial_ledger_entries VALUES (3,'REFUND'),(4,'SALE'),(4,'SALE');
              INSERT INTO refunds VALUES (8,'FAILED',70),(8,'FAILED',72),(9,'COMPLETED',70),(10,'REQUESTED',76);
            """)
            rows = [row for stmt in query.split(';') if stmt.strip() for row in db.execute(stmt)]
        self.assertTrue(all(level == 'INFO' for name, level, count in rows))
        self.assertEqual({name:count for name, _, count in rows}, dict(
            closed_with_ref=1, closed_without_ref=1, open=1, confirmed=1, unknown=1,
            cashfree=3, razorpay=2, has_payment_ref=1, no_reconciliation_attempt=2,
            has_sale=1, has_ticket=1, distinct_stale_refund_payments=1))

    def test_capacity_limits(self):
        for start in [True, False]:
            self.assertTrue(acceptable(GOOD, preflight=start))
            for issue in [dict(healthy=False), dict(cpu=85), dict(cpu=float('nan')), dict(loadPerCore=1.1),
                          dict(availableMiB=2047), dict(freeGiB=3)]:
                self.assertFalse(acceptable(dict(GOOD, **issue), preflight=start))
        self.assertFalse(acceptable(dict(GOOD, cpu=68), preflight=True))
        self.assertTrue(acceptable(dict(GOOD, cpu=68), preflight=False))

    @patch('staging_host.time.sleep')
    @patch('staging_host.http.client.HTTPSConnection')
    @patch('staging_host.http.client.HTTPConnection')
    def test_timing_requests_are_isolated(self, local, public, _sleep):
        for c in (local, public):
            response = c.return_value.getresponse.return_value
            response.status = 200
            response.read.return_value = b'ok\n'
        report = compare()
        self.assertEqual([30] * 4, [r['count'] for r in report.values()])
        local.assert_called_once_with('127.0.0.1', 4003, timeout=4)
        public.assert_called_once_with('staging-events.neelastack.com', timeout=4)
        for c in (local, public):
            calls = c.return_value.request.call_args_list
            self.assertEqual(len(calls), 60)
            for call in calls:
                self.assertEqual(call.args[1], '/edge-health')
                self.assertEqual(set(call.args[3]), {'Content-Type', 'Host'})
        public.return_value.getresponse.return_value.status = 302
        with self.assertRaises(ValueError):
            compare()

    @patch('staging_host.subprocess.run')
    def test_read_only_mfa_summary(self, run):
        run.side_effect = [MagicMock(stdout='{"twoAdmins":false}'), MagicMock(returncode=1)]
        self.assertEqual(readiness(), dict(twoAdmins=False, privilegedMfaRequired=False))
        cmd = run.call_args_list[0]
        self.assertIn('lakhdatar-staging-postgres', cmd.args[0])
        self.assertIn('BEGIN READ ONLY;', cmd.kwargs['input'])
        self.assertIn('ROLLBACK;', cmd.kwargs['input'])
        self.assertNotIn('MFA_ENCRYPTION_KEY', str(run.call_args_list))

    def test_wrapper_fails_closed_and_stops_only_its_load_container(self):
        with tempfile.TemporaryDirectory() as directory:
            tmp = Path(directory)
            # No network, docker daemon or SSH agent. The fake client simulates a failed health check.
            stubs = {
                'ssh': 'cat >/dev/null; echo "$*" >> "$TRACE"; [[ "$*" != *"$FAIL_AT" ]]',
                'sleep': '/bin/sleep 0.1',
                'docker': '''
echo "$1" >> "$TRACE"
if [[ "$1" == run ]]; then
  [[ -z "${STAGING_DEPLOY_SSH_KEY:-}" ]] || exit 3
  while [[ "$1" != --cidfile ]]; do shift; done
  printf "%064d" 1 > "$2"
  if [[ "$FAIL_AT" == watch ]]; then
    for i in {1..40}; do [[ -f "$TRACE.stop" ]] && exit 0; /bin/sleep 0.05; done
  fi
  exit "${LOAD_EXIT:-0}"
elif [[ "$1" == stop ]]; then
  [[ "${!#}" == "$(printf '%064d' 1)" ]] && touch "$TRACE.stop"
fi
''' }
            for cmd, script in stubs.items():
                path = tmp / cmd
                path.write_text('#!/bin/bash\nset -eu\n' + script)
                path.chmod(0o700)
            trace = tmp / 'trace'
            def exercise(**overrides):
                trace.write_text('')
                env = dict(BASE_URL='https://staging-events.neelastack.com', STAGING_DEPLOY_HOST='example.invalid',
                           STAGING_DEPLOY_SSH_KEY='test', STAGING_DEPLOY_KNOWN_HOSTS='test-host',
                           THOUSANDS_MAX_VUS='1000', K6_IMAGE='grafana/k6:2.2.0@sha256:' + 'a'*64,
                           TRACE=str(trace), PATH=directory + ':' + os.environ['PATH'], FAIL_AT='never')
                result = subprocess.run(['bash', 'infra/loadtest/guarded-staging.sh', 'thousands.js'],
                                        cwd=ROOT, capture_output=True, env={**env, **overrides}, timeout=8)
                return result.returncode, trace.read_text().splitlines()
            for invalid in [dict(BASE_URL='https://events.neelastack.com'), dict(THOUSANDS_MAX_VUS='1001'),
                            dict(FAIL_AT='start')]:
                code, calls = exercise(**invalid)
                self.assertNotEqual(code, 0)
                self.assertNotIn('run', calls)
            self.assertEqual(exercise(LOAD_EXIT='99')[0], 99)
            code, calls = exercise(FAIL_AT='watch')
            self.assertNotEqual(code, 0)
            self.assertIn('run', calls)
            self.assertTrue((tmp / 'trace.stop').exists())
            self.assertEqual(exercise()[0], 0)


if __name__ == '__main__':
    unittest.main()
