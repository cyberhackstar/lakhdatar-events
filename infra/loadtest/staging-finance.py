"""Read-only staging checks. No payment references or provider totals are written to logs."""
import json
from pathlib import Path
import re
import sys

RULES = Path(__file__).resolve().parents[1] / 'readiness/finance-invariants.sql'
GUARD = r"""
BEGIN READ ONLY;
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
FINISH = r"""
SELECT 'distinct_held_payments','WARN',count(DISTINCT payment_id) FROM refunds WHERE manual_review_required;
\else
SELECT 'unsafe_role';
\endif
ROLLBACK;
"""


def summary(rules, text):
    checks = re.findall(r"(?i)select\s+'([a-z_]+)'(?:\s+as\s+check_name)?,\s*'(FAIL|WARN)'", rules + FINISH)
    rows = text.splitlines()
    if not rows or rows[0] != 'role_ok' or len(checks) < 16 or len(rows) != len(checks)+1:
        raise ValueError()
    expected = dict(checks)
    if len(expected) != len(checks):
        raise ValueError()
    result = {'FAIL': {}, 'WARN': {}}
    for line in rows[1:]:
        name, severity, value = line.split('|')
        if expected.pop(name, None) != severity or not re.fullmatch('[0-9]{1,18}', value):
            raise ValueError()
        result[severity][name] = int(value)
    if expected:
        raise ValueError()
    return result


if __name__ == '__main__':
    rules = RULES.read_text()
    if sys.argv[1:] == ['query']:
        print(GUARD + rules + FINISH)
    elif sys.argv[1:] == ['report']:
        try:
            results = summary(rules, sys.stdin.read())
        except ValueError:
            sys.exit('Staging read-only role or finance results could not be verified.')
        print('STAGING_FINANCE', json.dumps(results))
        if any(results['FAIL'].values()):
            sys.exit('Financial invariant violation. Review the aggregate counts.')
    else:
        sys.exit(2)
