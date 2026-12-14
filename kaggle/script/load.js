import { SharedArray } from "k6/data";
import http from "k6/http";
import { check, sleep } from "k6";

export const options = {
  vus: Number(__ENV.USERS),
  duration: __ENV.DURATION,
  summaryTrendStats: ["med", "p(90)", "p(95)", "p(99)", "max"],
  thresholds: {
    http_req_duration: ["p(95)<500", "p(99)<1200"],
    http_req_failed: ["rate<0.01"],
    checks: ["rate>0.99"],
  },
};

const accounts = new SharedArray("accounts", () => JSON.parse(open(__ENV.ACCOUNTS_FILE)));
if (accounts.length < options.vus) throw new Error("Each VU needs its own account");

export default function () {
  const account = accounts[__VU - 1];
  const headers = { "Content-Type": "application/json" };
  if (__ENV.URL.includes("/api/cart")) headers.Authorization = "Bearer " + account.token;
  const url = __ENV.URL.replace("{cartItemId}", String(account.itemId));
  let body = null;
  if (__ENV.METHOD === "POST") {
    body = JSON.stringify({ email: account.email, password: "ByteMeDemo!2026" });
  }
  if (__ENV.METHOD === "PUT") body = JSON.stringify({ quantity: 1 + (__ITER % 2) });
  const response = http.request(__ENV.METHOD, url, body, { headers, tags: { name: __ENV.URL } });
  check(response, { "status 200": r => r.status === 200 });
  sleep(0.1);
}

export function handleSummary(data) {
  const metrics = data.metrics;
  const latency = metrics.http_req_duration.values;
  const result = {
    requests: metrics.http_reqs.values.count,
    rps: metrics.http_reqs.values.rate,
    failed: metrics.http_req_failed.values.rate,
    check_rate: metrics.checks.values.rate,
    p50_ms: latency.med,
    p90_ms: latency["p(90)"],
    p95_ms: latency["p(95)"],
    p99_ms: latency["p(99)"],
    max_ms: latency.max,
  };
  return { stdout: JSON.stringify(result) };
}
