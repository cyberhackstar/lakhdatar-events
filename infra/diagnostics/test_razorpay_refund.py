import json
import unittest
from unittest.mock import patch

from razorpay_refund import inspect, summarize

ROW = dict(attempts=3, manual=False, linked=False, receipt=True, due=False, events=0,
           payment='pay_private', order='order_private', error='private failure data')


class DiagnosticTests(unittest.TestCase):
    def test_only_matching_calls_and_bounded_fields(self):
        event = {'message': 'payment.provider.http.failed',
                 'http': {'status_code': 400}, 'provider': {'path': '/payments/pay_private/refund'}}
        log = [b'bad', b'null', json.dumps(event),
               json.dumps(dict(event, provider={'path': '/payments/pay_other/refund'})),
               json.dumps(dict(event, http={'status_code': 'private'})),
               json.dumps(dict(event, **{'provider.path': '/orders/order_private/payments',
                                         'http.status_code': 502}))]
        report = summarize(ROW, log)
        self.assertEqual({'submit_400': 1, 'payment_lookup_502': 1}, report['httpFailures'])
        self.assertEqual('other', report['error'])
        self.assertNotIn('private', json.dumps(report))

    @patch('subprocess.run')
    def test_rejects_untrusted_run(self, db):
        for run in ('', '1-0', '1-2\n', '1-2;id', '1-2-3', '01-1'):
            with self.assertRaises(ValueError):
                inspect(run)
        db.assert_not_called()

    @patch('subprocess.Popen')
    @patch('subprocess.run')
    def test_read_only_and_unambiguous_before_logs(self, db, logs):
        for result in ('', json.dumps(ROW) + '\n' + json.dumps(ROW)):
            db.return_value.stdout = result
            with self.assertRaises(ValueError):
                inspect('12345-1')
        self.assertIn('BEGIN READ ONLY', db.call_args.kwargs['input'])
        self.assertIn('lakhdatar-staging-postgres', db.call_args.args[0])
        logs.assert_not_called()


if __name__ == '__main__':
    unittest.main()
