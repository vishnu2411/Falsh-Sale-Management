// Many buyers reserve one product at one store. Fails if more units are reserved than exist.
//
//   docker run --rm --network host -v "$PWD/load:/load" grafana/k6 run /load/hot-product.js \
//     -e STOCK=1000 -e BUYERS=500 -e DURATION=20s
//
// Resets the product "load-test" at the store "load-test". Phase 6 adds the full mixed-traffic test.
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost';
const STOCK = Number(__ENV.STOCK || 1000);
const BUYERS = Number(__ENV.BUYERS || 500);
const JSON_BODY = { 'Content-Type': 'application/json' };
const PRODUCT = { store_id: 'load-test', product_id: 'load-test' };

const reserved = new Counter('reserved');
const soldOut = new Counter('sold_out');
const refused = new Counter('refused_429'); // the limit per user, the waiting room, or no room at all
const failed = new Counter('failed');

export const options = {
  scenarios: { buyers: { executor: 'constant-vus', vus: BUYERS, duration: __ENV.DURATION || '20s' } },
  thresholds: { reserved: [`count<=${STOCK}`], failed: ['count==0'] },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

// 409 and 429 are correct answers here, not errors.
http.setResponseCallback(http.expectedStatuses(200, 201, 409, 429));

export function setup() {
  const response = http.post(`${BASE}/api/eval/setup`, JSON.stringify({ ...PRODUCT, stock: STOCK, users: BUYERS }), { headers: JSON_BODY });
  check(response, { 'setup worked': (r) => r.status === 200 });
  return response.json('users').map((user) => user.token);
}

export default function (tokens) {
  const response = http.post(`${BASE}/api/cart/reserve`, JSON.stringify({ ...PRODUCT, qty: 1 }), {
    headers: { ...JSON_BODY, Authorization: `Bearer ${tokens[(__VU - 1) % tokens.length]}` },
  });
  if (response.status === 201) reserved.add(1);
  else if (response.status === 409) soldOut.add(1);
  else if (response.status === 429) refused.add(1);
  else {
    failed.add(1);
    console.error(`${response.status} ${response.error} ${response.body}`);
  }
}
