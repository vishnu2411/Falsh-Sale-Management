// The 8 PM sale: 500 stores, 20 products, 50,000 units, with three crowds at the same time.
//
//   browse  people opening a store's product list
//   hot     people hammering one product at one store, which sells out at once
//   buy     people buying: reserve, check out, then wait until the order is confirmed
//
// Run it with scripts/load-test.sh, which also checks the databases for overselling afterwards.
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost';
const RATE = Number(__ENV.RATE || 3000); // browse and hot requests a second at the peak
const BUYERS = Number(__ENV.BUYERS || 50); // new buyers a second at the peak
const SECONDS = Number(__ENV.SECONDS || 60); // length of the peak
const STORES = Number(__ENV.STORES || 500);
const PRODUCTS = Number(__ENV.PRODUCTS || 20);
const UNITS = Number(__ENV.UNITS || 5); // of each product at each store
const HOT = { store_id: 'sale-hot', product_id: 'hot', stock: 500 };
const USERS = 5000;
const JSON_BODY = { 'Content-Type': 'application/json' };

const STEPS = ['list', 'reserve hot', 'reserve', 'checkout', 'order status'];
const id = (step) => step.replace(/ /g, '_');
const times = {};
const counts = {};
for (const step of STEPS) {
  times[step] = new Trend(`time_${id(step)}`, true);
  counts[step] = {};
  for (const kind of ['done', 'sold_out', 'slow_down', 'failed']) counts[step][kind] = new Counter(`${id(step)}_${kind}`);
}
const orders = {};
for (const status of ['CONFIRMED', 'CANCELLED', 'REFUNDED', 'UNFINISHED']) orders[status] = new Counter(`order_${status}`);
const orderTime = new Trend('time_order', true);

const crowd = (exec, peak) => ({
  exec, executor: 'ramping-arrival-rate', startRate: 0, timeUnit: '1s', gracefulStop: '30s',
  preAllocatedVUs: Math.min(1000, Math.ceil(peak)), maxVUs: Math.max(200, Math.ceil(peak * 3)),
  stages: [{ duration: '10s', target: Math.ceil(peak) }, { duration: `${SECONDS}s`, target: Math.ceil(peak) }],
});

export const options = {
  scenarios: { browse: crowd('browse', RATE * 0.7), hot: crowd('hot', RATE * 0.3), buy: crowd('buy', BUYERS) },
  thresholds: { reserve_hot_done: [`count<=${HOT.stock}`] },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '5m', batch: 50, batchPerHost: 50,
};

const seed = (body) => ['POST', `${BASE}/api/eval/setup`, JSON.stringify(body), { headers: JSON_BODY }];

export function setup() {
  const all = [];
  for (let s = 0; s < STORES; s++) {
    for (let p = 0; p < PRODUCTS; p++) all.push(seed({ store_id: `sale-${s}`, product_id: `p${p}`, stock: UNITS, users: 1 }));
  }
  while (all.length) {
    for (const response of http.batch(all.splice(0, 50))) {
      if (response.status !== 200) throw new Error(`Setup failed: ${response.status} ${response.body}`);
    }
  }
  const users = http.post(...seed({ ...HOT, users: USERS }).slice(1)).json('users');
  return users.map((user) => user.token);
}

function call(step, method, path, body, headers) {
  const response = http.request(method, BASE + path, body && JSON.stringify(body), { headers: { ...JSON_BODY, ...headers }, tags: { name: step } });
  const kind = { 200: 'done', 201: 'done', 409: 'sold_out', 429: 'slow_down' }[response.status] || 'failed';
  counts[step][kind].add(1);
  times[step].add(response.timings.duration);
  return response;
}

const any = (n) => Math.floor(Math.random() * n);
const auth = (tokens) => ({ Authorization: `Bearer ${tokens[any(tokens.length)]}` });

export function browse() {
  call('list', 'GET', `/api/stores/sale-${any(STORES)}/products`);
}

export function hot(tokens) {
  call('reserve hot', 'POST', '/api/cart/reserve', { store_id: HOT.store_id, product_id: HOT.product_id, qty: 1 }, auth(tokens));
}

export function buy(tokens) {
  const user = auth(tokens);
  // Does what a 429 asks, a few times.
  const patiently = (send) => {
    let response = send();
    for (let i = 0; i < 5 && response.status === 429; i++) {
      sleep(Number(response.headers['Retry-After']));
      response = send();
    }
    return response;
  };
  const item = { store_id: `sale-${any(STORES)}`, product_id: `p${any(PRODUCTS)}`, qty: 1 };
  const held = patiently(() => call('reserve', 'POST', '/api/cart/reserve', item, user));
  if (held.status !== 201) return;
  const reservation = held.json('reservation_id');
  const started = Date.now();
  const order = patiently(() => call('checkout', 'POST', '/api/checkout', { reservation_id: reservation }, { ...user, 'Idempotency-Key': reservation }));
  if (order.status !== 201) return;
  for (let i = 0; i < 60; i++) {
    sleep(0.5);
    const status = call('order status', 'GET', `/api/orders/${order.json('id')}`, null, user).json('status');
    if (status in orders) {
      orders[status].add(1);
      if (status === 'CONFIRMED') orderTime.add(Date.now() - started);
      return;
    }
  }
  orders.UNFINISHED.add(1);
}

export function handleSummary({ metrics }) {
  const count = (name) => metrics[name]?.values.count || 0;
  const n = (value) => String(Math.round(value)).replace(/\B(?=(\d{3})+$)/g, ',');
  const time = (name) => (metrics[name] ? ['med', 'p(95)', 'p(99)'].map((key) => `${n(metrics[name].values[key])} ms`) : ['-', '-', '-']);
  const kinds = ['done', 'sold_out', 'slow_down', 'failed'];
  const total = (kind) => STEPS.reduce((sum, step) => sum + count(`${id(step)}_${kind}`), 0);
  const requests = kinds.reduce((sum, kind) => sum + total(kind), 0);
  const lines = [
    '| Request | Answered | Sold out | Slow down | Failed | Median | p95 | p99 |',
    '| --- | --- | --- | --- | --- | --- | --- | --- |',
    ...STEPS.map((step) => `| ${step} | ${kinds.map((kind) => n(count(`${id(step)}_${kind}`))).join(' | ')} | ${time(`time_${id(step)}`).join(' | ')} |`),
    '',
    `Target: ${n(RATE)} requests and ${n(BUYERS)} new buyers a second for ${SECONDS} s, after 10 s of build-up.`,
    `Sent: ${n(requests)} requests, about ${n(requests / (SECONDS + 5))} a second at the peak. Not sent because the system or this machine was too slow: ${n(count('dropped_iterations'))}.`,
    `Failed: ${((100 * total('failed')) / requests).toFixed(3)}%.`,
    `Hot product: ${n(count('reserve_hot_done'))} of ${HOT.stock} units reserved.`,
    `Orders: ${Object.keys(orders).map((status) => `${n(count(`order_${status}`))} ${status.toLowerCase()}`).join(', ')}. Checkout to confirmed: ${time('time_order').slice(0, 2).join(' median, ')} p95.`,
  ];
  return { stdout: `\n${lines.join('\n')}\n` };
}
