import http from 'k6/http';
import { check } from 'k6';

// k6 load test for POST /transfers.
// 80% of requests move money between the hottest 1% of accounts (hot accounts);
// the remaining 20% use pairs drawn from all other accounts.
//
// Run with the pinned Docker image:
//   docker run --rm -v "${PWD}/load:/scripts" grafana/k6:0.57.0 run \
//     -e BASE_URL=http://host.docker.internal:8080 /scripts/transfer.js

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const NUM_ACCOUNTS = Number(__ENV.ACCOUNTS || 200);
const HOT_FRACTION = 0.01;
const HOT_TRAFFIC_SHARE = 0.8;

export const options = {
  setupTimeout: '180s',
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(50)', 'p(95)', 'p(99)'],
  scenarios: {
    transfers: {
      executor: 'constant-vus',
      vus: Number(__ENV.VUS || 50),
      duration: __ENV.DURATION || '60s',
    },
  },
};

function createAccount(name) {
  const response = http.post(`${BASE_URL}/accounts`, JSON.stringify({ ownerName: name }), {
    headers: { 'Content-Type': 'application/json' },
  });
  if (response.status !== 201) {
    throw new Error(`create account failed: ${response.status} ${response.body}`);
  }
  return response.json('id');
}

function deposit(fromAccountId, toAccountId, amountPaise, key) {
  const response = http.post(
    `${BASE_URL}/transfers`,
    JSON.stringify({ fromAccountId, toAccountId, amountPaise }),
    { headers: { 'Content-Type': 'application/json', 'Idempotency-Key': key } }
  );
  if (response.status !== 201) {
    throw new Error(`setup deposit failed: ${response.status} ${response.body}`);
  }
}

export function setup() {
  const runId = `${Date.now()}`;
  const hotCount = Math.max(1, Math.round(NUM_ACCOUNTS * HOT_FRACTION));
  const accounts = [];

  for (let i = 0; i < NUM_ACCOUNTS; i++) {
    const id = createAccount(`load-${runId}-${i}`);
    accounts.push(id);
    // SYSTEM (id 1) is allowed to go negative; each deposit is a balanced transfer.
    deposit(1, id, 10000000000, `load-setup-${runId}-${i}`);
  }

  return {
    runId,
    hot: accounts.slice(0, hotCount),
    cold: accounts.slice(hotCount),
  };
}

export default function (data) {
  const useHotTraffic = Math.random() < HOT_TRAFFIC_SHARE;
  let fromAccountId;
  let toAccountId;

  if (useHotTraffic) {
    const fromIndex = Math.floor(Math.random() * data.hot.length);
    let toIndex = Math.floor(Math.random() * data.hot.length);
    if (toIndex === fromIndex) {
      toIndex = (fromIndex + 1) % data.hot.length;
    }
    fromAccountId = data.hot[fromIndex];
    toAccountId = data.hot[toIndex];
  } else {
    const fromIndex = Math.floor(Math.random() * data.cold.length);
    let toIndex = Math.floor(Math.random() * data.cold.length);
    if (toIndex === fromIndex) {
      toIndex = (fromIndex + 1) % data.cold.length;
    }
    fromAccountId = data.cold[fromIndex];
    toAccountId = data.cold[toIndex];
  }

  const amountPaise = 1 + Math.floor(Math.random() * 100);
  const idempotencyKey = `load-${data.runId}-${__VU}-${__ITER}`;

  const response = http.post(
    `${BASE_URL}/transfers`,
    JSON.stringify({ fromAccountId, toAccountId, amountPaise }),
    {
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': idempotencyKey },
      tags: { traffic: useHotTraffic ? 'hot' : 'cold' },
    }
  );

  check(response, {
    'transfer accepted (201)': (r) => r.status === 201,
  });
}
