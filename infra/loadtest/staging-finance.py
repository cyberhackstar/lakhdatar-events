"""Read-only staging checks. No payment references or provider totals are written to logs."""
import json
from pathlib import Path
import re
import sys

RULES = Path(__file__).resolve().parents[1] / 'readiness/finance-invariants.sql'
GUARD = r"""
BEGIN READ ONLY;
SET TRANSACTION ISOLATION LEVEL REPEATABLE READ;
SET LOCAL statement_timeout='15s';
SET LOCAL lock_timeout='1s';
SELECT current_database()='lakhdatar_staging' AND current_user='readiness_readonly'
  AND NOT (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls)
  AND NOT EXISTS (
    SELECT FROM pg_tables WHERE schemaname='public' AND has_table_privilege(
      current_user,format('%I.%I', schemaname,tablename),'INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER'))
  AS safe_role FROM pg_roles WHERE rolname = current_user
\gset
\if :safe_role
SELECT 'role_ok';
"""
# Count payments, not ticket or attempt rows. Keep the same cutoff and database snapshot
# as the original warnings. A closed reservation alone cannot rule out a late charge.
BREAKDOWN = """
WITH stale AS (
    SELECT p.id, p.order_id, p.provider, p.provider_payment_id, p.last_reconciled_at,
           CASE WHEN o.status IN ('CANCELLED','EXPIRED') THEN
                  CASE WHEN p.provider_order_id IS NULL THEN 'closed_without_ref' ELSE 'closed_with_ref' END
                WHEN o.status IN ('CREATED','AWAITING_PAYMENT') THEN 'open'
                WHEN o.status = 'CONFIRMED' THEN 'confirmed'
                ELSE 'unknown' END AS bucket
    FROM payments p LEFT JOIN orders o ON o.id=p.order_id
    WHERE p.status IN ('CREATED','PENDING','PAYMENT_INITIATED')
      AND p.created_at < now() - make_interval(hours => :stale_hours)
)
SELECT 'closed_without_ref','INFO',count(*) FROM stale WHERE bucket='closed_without_ref'
UNION ALL SELECT 'closed_with_ref','INFO',count(*) FROM stale WHERE bucket='closed_with_ref'
UNION ALL SELECT 'open','INFO',count(*) FROM stale WHERE bucket='open'
UNION ALL SELECT 'confirmed','INFO',count(*) FROM stale WHERE bucket='confirmed'
UNION ALL SELECT 'unknown','INFO',count(*) FROM stale WHERE bucket='unknown'
UNION ALL SELECT 'razorpay','INFO',count(*) FROM stale WHERE provider='RAZORPAY'
UNION ALL SELECT 'cashfree','INFO',count(*) FROM stale WHERE provider='CASHFREE'
UNION ALL SELECT 'has_payment_ref','INFO',count(*) FROM stale WHERE provider_payment_id IS NOT NULL
UNION ALL SELECT 'no_reconciliation_attempt','INFO',count(*) FROM stale WHERE last_reconciled_at IS NULL
UNION ALL SELECT 'has_sale','INFO',count(*) FROM stale p WHERE EXISTS
    (SELECT 1 FROM financial_ledger_entries l WHERE l.payment_id=p.id AND l.entry_type='SALE')
UNION ALL SELECT 'has_ticket','INFO',count(*) FROM stale p WHERE EXISTS
    (SELECT 1 FROM tickets t WHERE t.order_id=p.order_id);
SELECT 'distinct_stale_refund_payments','INFO',count(DISTINCT payment_id) FROM refunds
WHERE status IN ('REQUESTED','PROCESSING','FAILED') AND created_at < now() - make_interval(hours => :stale_hours);
"""
FINISH = BREAKDOWN + r"""
SELECT 'distinct_held_payments','WARN',count(DISTINCT payment_id) FROM refunds WHERE manual_review_required;
\else
SELECT 'unsafe_role';
\endif
ROLLBACK;
"""


def summary(rules, text):
    checks = re.findall(r"(?i)select\s+'([a-z_]+)'(?:\s+as\s+check_name)?,\s*'(FAIL|WARN|INFO)'", rules + FINISH)
    rows = text.splitlines()
    if (not rows or rows[0] != 'role_ok' or sum(level != 'INFO' for _, level in checks) < 16
            or len(rows) != len(checks)+1):
        raise ValueError()
    expected = dict(checks)
    if len(expected) != len(checks):
        raise ValueError()
    result = {'FAIL': {}, 'WARN': {}, 'INFO': {}}
    for line in rows[1:]:
        name, severity, value = line.split('|')
        if expected.pop(name, None) != severity or not re.fullmatch('[0-9]{1,18}', value):
            raise ValueError()
        result[severity][name] = int(value)
    warnings, info = result['WARN'], result['INFO']
    partitions = ('closed_without_ref', 'closed_with_ref', 'open', 'confirmed', 'unknown')
    total = warnings.get('stale_pending_payments')
    if expected or sum(info[key] for key in partitions) != total:
        raise ValueError()
    if (info['razorpay'] + info['cashfree'] > total
            or any(count > total for key, count in info.items() if key != 'distinct_stale_refund_payments')
            or info['distinct_stale_refund_payments'] > warnings['refunds_stuck']
            or warnings['distinct_held_payments'] > warnings['refunds_needing_manual_review']):
        raise ValueError()
    return result


if __name__ == '__main__':
    rules = RULES.read_text()
    if sys.argv[1:] == ['query']:
        print(GUARD + rules + FINISH)
    elif sys.argv[1:] == ['report']:
        try:
            results = summary(rules, sys.stdin.read())
        except (KeyError, ValueError):
            sys.exit('Staging read-only role or finance results could not be verified.')
        print('STAGING_FINANCE', json.dumps(results))
        if any(results['FAIL'].values()):
            sys.exit('Financial invariant violation. Review the aggregate counts.')
    else:
        sys.exit(2)
