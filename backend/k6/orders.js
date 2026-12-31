import http from 'k6/http';
import { check } from 'k6';
import { Rate, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const base = __ENV.GATEWAY_URL;
const run = __ENV.RUN_ID;
const eligible = new Set((__ENV.READY_UIDS || '').split(',').filter(Boolean));
if (!base || !run || eligible.size === 0) {
  throw new Error('Set GATEWAY_URL, RUN_ID and READY_UIDS');
}

const errors = new Rate('order_errors');
const orderDuration = new Trend('order_duration_ms', true);
export const options = {
  scenarios: {
    orders: {
      executor: 'constant-arrival-rate',
      rate: Number(__ENV.RPS || 100),
      timeUnit: '1s',
      duration: __ENV.DURATION || '10s',
      preAllocatedVUs: 24,
      maxVUs: 60,
    },
  },
  summaryTrendStats: ['avg', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    order_errors: ['rate==0'],
    dropped_iterations: ['count==0'],
  },
};

export default function () {
  const orderId = run + '-' + exec.scenario.iterationInTest;
  const response = http.post(base + '/api/v1/orders',
    JSON.stringify({ order_id: orderId, amount_minor: 12500, currency: 'RUB' }),
    { headers: { 'Content-Type': 'application/json' }, timeout: '5s', redirects: 0 });
  let body;
  try {
    body = response.json();
  } catch (_) {
    body = {};
  }
  const uid = response.headers['X-Cortex-Selected-Pod'];
  const ok = check(response, {
    '200 paid with matching ready UID': (r) => r.status === 200 && body.status === 'paid' &&
      body.order_id === orderId && uid === body.order_pod_uid && eligible.has(uid),
  });
  const tags = { phase: __ENV.PHASE || 'steady', selected_uid: eligible.has(uid) ? uid : 'unmatched',
    http_status: String(response.status) };
  errors.add(!ok, tags);
  orderDuration.add(response.timings.duration, tags);
}

export function handleSummary(data) {
  return { [__ENV.SUMMARY || 'gateway-summary.json']: JSON.stringify(data, null, 2) + '\n' };
}
