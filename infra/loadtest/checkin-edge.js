// Measure the public path to NGINX on the same runner, with no scanner credentials or ticket data.
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { Trend } from 'k6/metrics';

const url = 'https://staging-events.neelastack.com/edge-health';
const body = JSON.stringify({ sample: 'x'.repeat(240) });
const getDuration = new Trend('edge_get_duration', true);
const postDuration = new Trend('edge_post_duration', true);
const getWait = new Trend('edge_get_waiting', true);
const postWait = new Trend('edge_post_waiting', true);

export const options = {
  scenarios: {
    edge: {
      executor: 'constant-arrival-rate', rate: 2, timeUnit: '1s', duration: '60s',
      preAllocatedVUs: 10, maxVUs: 10
    }
  },
  thresholds: { checks: ['rate==1'], dropped_iterations: ['count==0'] }
};

export default function () {
  const post = exec.scenario.iterationInTest % 2 === 1;
  const res = http.request(post ? 'POST' : 'GET', url, post ? body : null, {
    redirects: 0,
    timeout: '4s',
    headers: post ? { 'Content-Type': 'application/json' } : {}
  });
  if (!check(res, { 'edge returned expected health response': r => r.status === 200 && r.body?.trim() === 'ok' })) return;
  (post ? postDuration : getDuration).add(res.timings.duration);
  (post ? postWait : getWait).add(res.timings.waiting);
}
