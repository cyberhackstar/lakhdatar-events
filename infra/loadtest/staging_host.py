"""Read-only staging measurements executed over pinned SSH. Only aggregates leave the VM."""
import http.client
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

DOMAIN = 'staging-events.neelastack.com'
SERVICES = ('postgres', 'redis', 'backend', 'web', 'edge')


def ticks():
    fields = Path('/proc/stat').read_text().splitlines()[0].split()
    values = [int(x) for x in fields[1:9]]
    return sum(values), values[3]


def sample():
    before, idle = ticks()
    time.sleep(1)
    after, idle2 = ticks()
    cpu = 100 * (1 - (idle2 - idle) / (after - before))
    memory = next(int(row.split()[1]) for row in Path('/proc/meminfo').read_text().splitlines()
                  if row.startswith('MemAvailable:'))
    names = ['lakhdatar-staging-' + name for name in SERVICES]
    health = subprocess.check_output(
        ['docker', 'inspect', '--format', '{{.State.Health.Status}}', *names],
        text=True, timeout=5, stderr=subprocess.DEVNULL).splitlines()
    return dict(cpu=round(cpu, 1), loadPerCore=round(os.getloadavg()[0] / os.cpu_count(), 3),
                availableMiB=memory // 1024, freeGiB=shutil.disk_usage('/').free // 2**30,
                healthy=health == ['healthy'] * len(names))


def acceptable(row, *, preflight):
    return (row['healthy'] is True and 0 <= row['cpu'] < (65 if preflight else 85)
            and 0 <= row['loadPerCore'] < (0.8 if preflight else 1.1)
            and row['availableMiB'] >= 2048 and row['freeGiB'] >= 4)


def read_health(connection, post):
    start = time.monotonic()
    connection.request('POST' if post else 'GET', '/edge-health',
                       json.dumps({'sample': 'x' * 240}) if post else None,
                       {'Host': DOMAIN, 'Content-Type': 'application/json'})
    r = connection.getresponse()
    if r.status != 200 or r.read(256).strip() != b'ok':
        raise ValueError()
    return (time.monotonic() - start) * 1000


def compare():
    # Same small request, interleaved between loopback and the public route.
    local = http.client.HTTPConnection('127.0.0.1', 4003, timeout=4)
    public = http.client.HTTPSConnection(DOMAIN, timeout=4)
    data = {x: [] for x in ['localGet', 'localPost', 'publicGet', 'publicPost']}
    try:
        for i in range(60):
            start = time.monotonic()
            post = i % 2 == 1
            for label, conn in [('local', local), ('public', public)]:
                data[label + ('Post' if post else 'Get')].append(read_health(conn, post))
            time.sleep(max(0, 0.5 - (time.monotonic() - start)))
    finally:
        public.close()
        local.close()
    return {k: dict(count=len(v), p95_ms=round(sorted(v)[math.ceil(len(v) * .95) - 1], 2))
            for k, v in data.items()}


def readiness():
    query = """
        BEGIN READ ONLY;
        SET LOCAL statement_timeout = '5s';
        SELECT json_build_object(
            'unEnrolled', count(*) filter(where enabled and role in ('ADMIN','ORGANIZER','EVENT_MANAGER','FINANCE')
                                          and (mfa_enabled is not true or mfa_secret_enc is null)),
            'twoAdmins', count(*) filter(where enabled and role='ADMIN' and mfa_enabled
                                          and mfa_secret_enc is not null) >= 2,
            'financeRoleExists', exists(select 1 from pg_roles where rolname='readiness_readonly'))
        FROM users HAVING current_database() = 'lakhdatar_staging';
        ROLLBACK;
    """
    result = subprocess.run(
        ['docker', 'exec', '-i', 'lakhdatar-staging-postgres', 'psql', '-XqAtw',
         '-U', 'lakhdatar', '-d', 'lakhdatar_staging', '-v', 'ON_ERROR_STOP=1'],
        input=query, text=True, capture_output=True, timeout=10, check=True)
    data = json.loads(result.stdout)
    flag = subprocess.run(['docker', 'exec', 'lakhdatar-staging-backend', 'sh', '-c',
                           '[ "$APP_ENV" = staging ] && [ "$MFA_REQUIRED_FOR_PRIVILEGED" = true ]'],
                          capture_output=True, timeout=5)
    data['privilegedMfaRequired'] = flag.returncode == 0
    return data


if __name__ == '__main__':
    if sys.argv[1:] in (['start'], ['watch']):
        values = sample()
        print('STAGING_HOST', json.dumps(values))
        sys.exit(0 if acceptable(values, preflight=sys.argv[1] == 'start') else 2)
    if sys.argv[1:] != ['review']:
        sys.exit(2)
    failed = False
    for name, check in [('STAGING_HOST', sample), ('STAGING_MFA', readiness), ('STAGING_PATH', compare)]:
        try:
            print(name, json.dumps(check()), flush=True)
        except Exception:
            print(name, 'unavailable', flush=True)
            failed = True
    sys.exit(1 if failed else 0)
