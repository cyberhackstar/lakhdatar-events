#!/usr/bin/env bash
# Only standalone public reads run here. No provisioning or checkout credentials.
set -euo pipefail
cd "$(dirname "$0")/../.."
[[ "$BASE_URL" == 'https://staging-events.neelastack.com' ]]
[[ "$STAGING_DEPLOY_HOST" =~ ^(ubuntu@)?[a-zA-Z0-9][a-zA-Z0-9._:-]*$ ]]
[[ "$1" == 'thousands.js' || "$1" == 'staging-review' ]]
umask 077
tmp="$(mktemp -d)"
cleanup() {
  if [[ -s "$tmp/cid" ]]; then
    cid="$(cat "$tmp/cid")"
    if [[ "$cid" =~ ^[0-9a-f]{64}$ ]]; then docker stop --time 5 "$cid" >/dev/null 2>&1 || true; fi
  fi
  rm -rf "$tmp"
}
trap cleanup EXIT
trap 'exit 130' INT TERM
printf '%s\n' "$STAGING_DEPLOY_SSH_KEY" > "$tmp/key"
printf '%s\n' "$STAGING_DEPLOY_KNOWN_HOSTS" > "$tmp/hosts"
unset STAGING_DEPLOY_SSH_KEY STAGING_DEPLOY_KNOWN_HOSTS
host_sample() {
  timeout "$2" ssh -i "$tmp/key" -o IdentitiesOnly=yes -o BatchMode=yes -o ConnectTimeout=8 \
    -o StrictHostKeyChecking=yes -o UserKnownHostsFile="$tmp/hosts" \
    "ubuntu@${STAGING_DEPLOY_HOST#ubuntu@}" "python3 - $1" < infra/loadtest/staging_host.py
}
if [[ "$1" == 'staging-review' ]]; then
  # These availability checks cannot substitute for human review or an R2 result.
  result=0
  for page in privacy terms refund-policy; do
    term="${page%-policy}"
    if curl --silent --fail --max-time 15 -o "$tmp/page" -w '%{http_code}' "$BASE_URL/$page" | grep -qx 200 &&
       [[ "$(wc -c < "$tmp/page")" -gt 2000 ]] && grep -qi "$term" "$tmp/page"; then
      echo "PAGE $page available"
    else
      echo "PAGE $page unavailable"
      result=1
    fi
  done
  host_sample review 120 || result=1
  # Use the dedicated staging role directly. No fallback to the application user.
  if ! python3 infra/loadtest/staging-finance.py query |
      timeout 45 ssh -i "$tmp/key" -o IdentitiesOnly=yes -o BatchMode=yes -o ConnectTimeout=8 \
        -o StrictHostKeyChecking=yes -o UserKnownHostsFile="$tmp/hosts" \
        "ubuntu@${STAGING_DEPLOY_HOST#ubuntu@}" \
        'docker exec -i lakhdatar-staging-postgres psql -X -qAtw -U readiness_readonly -d lakhdatar_staging -v ON_ERROR_STOP=1 -v stale_hours=24' \
        2>"$tmp/finance-errors" | python3 infra/loadtest/staging-finance.py report; then
    echo 'Staging finance preflight failed. Check read-only role access and invariant counts.'
    result=1
  fi
  exit "$result"
fi

[[ "$THOUSANDS_MAX_VUS" =~ ^([1-9][0-9]{0,2}|1000)$ ]] && (( THOUSANDS_MAX_VUS >= 25 )) || exit 2
[[ "$K6_IMAGE" =~ ^grafana/k6:[0-9.]+@sha256:[0-9a-f]{64}$ ]] || exit 2
mkdir -p loadtest-results
docker pull "$K6_IMAGE" >/dev/null
host_sample start 20 || { echo 'Capacity check failed. No traffic started.'; exit 2; }
docker run --rm -i --net=host --user "$(id -u):$(id -g)" --cidfile "$tmp/cid" \
  -v "$PWD/loadtest-results:/results" -e BASE_URL -e THOUSANDS_MAX_VUS -e THOUSANDS_RAMP -e THOUSANDS_HOLD \
  "$K6_IMAGE" run --quiet --summary-trend-stats='med,p(95),p(99),max' \
  --summary-export=/results/thousands.json - < infra/loadtest/thousands.js &
job=$!
while kill -0 "$job" 2>/dev/null; do
  sleep 10
  if ! kill -0 "$job" 2>/dev/null; then break; fi
  host_sample watch 20 || { echo 'Host pressure, unavailable metrics or unhealthy service. Stopping ramp.'; exit 2; }
done
wait "$job"
host_sample watch 20
