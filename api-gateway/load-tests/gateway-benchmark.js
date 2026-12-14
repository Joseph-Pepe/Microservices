import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

// Tests the real L7 proxy path (edge JWT validation → Valkey GCRA EVALSHA → AdaptiveConcurrencyFilter → SignInternalAuth HS256 minting → downstream vector-service → PostgreSQL), single-user quota exhaustion, and optional SSE/overload shedding.

const BASE_URL = __ENV.GATEWAY_URL || 'http://localhost:8080';
const TOKEN_PREFIX = __ENV.TOKEN_PREFIX || 'user.k6-load-';
const STATIC_BEARER_TOKEN = __ENV.BEARER_TOKEN || '';
const ENABLE_SSE_SCENARIO = (__ENV.ENABLE_SSE_SCENARIO || 'false').toLowerCase() === 'true';
const EXPECT_DEBUG_HEADERS = (__ENV.EXPECT_DEBUG_HEADERS || 'false').toLowerCase() === 'true';
const SSE_PATH = __ENV.SSE_PATH || '/api/vectors/stream/chat';

const ok200 = new Counter('gateway_ok_200');
const rateLimited429 = new Counter('gateway_rate_limited_429');
const loadShed503 = new Counter('gateway_load_shed_503');
const burstAllowed200 = new Counter('gateway_burst_allowed_200');
const burstBlocked429 = new Counter('gateway_burst_blocked_429');
const unexpectedErrors = new Rate('gateway_unexpected_errors');
const proxyLatencyMs = new Trend('gateway_proxy_latency_ms', true);
const sseTtfbMs = new Trend('gateway_sse_ttfb_ms', true);

export const options = {
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    // 1. Steady + ramping end-to-end authenticated proxy traffic (arrival-rate avoids coordinated omission)
    authenticated_proxy_ramp: {
      executor: 'ramping-arrival-rate',
      startRate: 20,
      timeUnit: '1s',
      preAllocatedVUs: 100,
      maxVUs: 500,
      stages: [
        { target: 50, duration: '15s' },
        { target: 200, duration: '30s' },
        { target: 400, duration: '30s' },
        { target: 0, duration: '10s' },
      ],
      exec: 'authenticatedVectorProxy',
    },

    // 2. True concurrent 20-VU burst racing simultaneously against a single 10-req/30s GCRA bucket
    single_user_quota_burst: {
      executor: 'shared-iterations',
      vus: 20,
      iterations: 20,
      startTime: '5s',
      exec: 'rateLimitBurstProbe',
    },

    // 3. Optional long-lived AI SSE concurrency stress (tracks TTFB independent of full stream duration)
    ...(ENABLE_SSE_SCENARIO
      ? {
          ai_sse_concurrency: {
            executor: 'constant-vus',
            vus: Number(__ENV.SSE_VUS || 50),
            duration: '30s',
            exec: 'sseStreamingCheck',
          },
        }
      : {}),
  },
  thresholds: {
    gateway_unexpected_errors: ['rate<0.01'],
    gateway_proxy_latency_ms: ['p(95)<200', 'p(99)<500', 'p(99.9)<1000'],
    gateway_burst_allowed_200: ['count==10'],
    gateway_burst_blocked_429: ['count==10'],
    ...(ENABLE_SSE_SCENARIO ? { gateway_sse_ttfb_ms: ['p(95)<500', 'p(99)<1500'] } : {}),
  },
};

function authHeaders(subjectSuffix) {
  const token = STATIC_BEARER_TOKEN
    ? STATIC_BEARER_TOKEN
    : `${TOKEN_PREFIX}${subjectSuffix}`;
  return {
    Authorization: `Bearer ${token}`,
    'Content-Type': 'application/json',
  };
}

export function authenticatedVectorProxy() {
  // Cap synthetic user cardinality to <= 5,000 so Valkey failover tests stay cleanly inside the 10k fallback cap
  const bucketId = `u-${((__VU - 1) * 10 + (__ITER % 10)) % 5000}`;
  const payload = JSON.stringify({ x: 3.0, y: 4.0, z: 12.0 });

  const res = http.post(`${BASE_URL}/api/vectors/calculateMagnitude`, payload, {
    headers: authHeaders(bucketId),
    tags: { scenario: 'authenticated_proxy' },
  });

  proxyLatencyMs.add(res.timings.duration);

  if (res.status === 200) {
    ok200.add(1);
    unexpectedErrors.add(0);
  } else if (res.status === 429) {
    rateLimited429.add(1);
    unexpectedErrors.add(0);
  } else if (res.status === 503) {
    loadShed503.add(1);
    unexpectedErrors.add(0);
  } else {
    unexpectedErrors.add(1);
  }

  const checks = {
    'valid proxy or protective status (200/429/503)': (r) =>
      r.status === 200 || r.status === 429 || r.status === 503,
  };
  if (EXPECT_DEBUG_HEADERS) {
    checks['concurrency debug headers emitted'] = (r) =>
      r.status === 429 ||
      (r.headers['X-Concurrency-Limit'] !== undefined && r.headers['X-Concurrency-Inflight'] !== undefined);
  }
  check(res, checks);
}

export function rateLimitBurstProbe() {
  const payload = JSON.stringify({
    v1: { x: 1.0, y: 2.0, z: 3.0 },
    v2: { x: 4.0, y: 5.0, z: 6.0 },
  });

  const res = http.post(`${BASE_URL}/api/vectors/addVectors`, payload, {
    headers: authHeaders('burst-probe-single-user'),
    tags: { scenario: 'rate_limit_burst' },
  });

  if (res.status === 200) {
    burstAllowed200.add(1);
  } else if (res.status === 429) {
    burstBlocked429.add(1);
    check(res, {
      '429 includes Retry-After & X-RateLimit-Remaining=0': (r) =>
        r.headers['Retry-After'] !== undefined && r.headers['X-RateLimit-Remaining'] === '0',
    });
  } else {
    unexpectedErrors.add(1);
  }
}

export function sseStreamingCheck() {
  const res = http.get(`${BASE_URL}${SSE_PATH}`, {
    headers: authHeaders(`sse-${__VU}`),
    timeout: '65s',
    tags: { scenario: 'sse_stream' },
  });

  sseTtfbMs.add(res.timings.waiting);

  check(res, {
    'SSE stream completed or cleanly shed (200/503)': (r) => r.status === 200 || r.status === 503,
  });
  sleep(0.2);
}