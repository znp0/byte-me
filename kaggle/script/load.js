import { SharedArray } from "k6/data";
import exec from "k6/execution";
import http from "k6/http";
import { Trend } from "k6/metrics";
import { check, sleep } from "k6";

export const options = {
  vus: Number(__ENV.USERS),
  duration: __ENV.DURATION,
  maxRedirects: 0,
  summaryTrendStats: ["med", "p(90)", "p(95)", "p(99)", "max"],
  thresholds: {
    http_req_duration: ["p(95)<500", "p(99)<1200"],
    http_req_failed: ["rate<0.01"],
    checks: ["rate>0.99"],
  },
};

const accounts = new SharedArray("accounts", () => JSON.parse(open(__ENV.ACCOUNTS_FILE)));
if (accounts.length < options.vus) throw new Error("Each VU needs its own account");
const expectedFoods = JSON.parse(__ENV.EXPECTED_FOODS);
const successfulLatency = new Trend("successful_duration", true);

function validFood(food) {
  return food && Number.isInteger(food.id) && food.status === "ACTIVE" &&
    typeof food.name === "string" && food.name.trim().length > 0 &&
    typeof food.price === "number" && food.price > 0 &&
    Number.isInteger(food.stockQuantity) && food.stockQuantity >= 0;
}

function validList(body) {
  return Array.isArray(body) && body.length === expectedFoods.length &&
    body.every((food, i) => validFood(food) && food.id === expectedFoods[i]);
}

function validCart(body, account, quantity) {
  return body && body.id === account.userId && body.userId === account.userId &&
    Array.isArray(body.items) && body.items.length === expectedFoods.length &&
    body.items.every((item, i) => item && item.id === account.itemId + i &&
      validFood(item.food) && item.food.id === expectedFoods[i] &&
      item.quantity === (i === 0 ? quantity : i === 1 ? 1 : 2));
}

function validLogin(body, account) {
  return body && body.tokenType === "Bearer" && typeof body.accessToken === "string" &&
    body.accessToken.trim().length > 0 && Number.isInteger(body.expiresIn) && body.expiresIn > 0 &&
    body.user && body.user.id === String(account.userId) && body.user.email === account.email &&
    body.user.role === "CUSTOMER" && body.user.status === "ACTIVE";
}

const contracts = {
  foods: { statuses: [200], valid: validList },
  search: { statuses: [200], valid: validList },
  cart: { statuses: [200], valid: (body, account) => validCart(body, account, 2) },
  login: { statuses: [200], valid: validLogin },
  cart_write: { statuses: [200], valid: validCart },
};
const contract = contracts[__ENV.API];
if (!contract) throw new Error("Unknown API");
http.setResponseCallback(http.expectedStatuses(...contract.statuses));

function classify(response, account, quantity) {
  const status = response.status;
  if (!status) return ["error", "TRANSPORT_" + (response.error_code || "UNKNOWN")];
  const rejected = status === 429 || status === 503;
  let body;
  try {
    body = JSON.parse(response.body);
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw error;
    if (!rejected && contract.statuses.includes(status)) return ["error", "INVALID_JSON"];
  }
  if (rejected || !contract.statuses.includes(status)) {
    const code = body && typeof body.code === "string" && /^[A-Za-z0-9_.-]{1,80}$/.test(body.code)
      ? body.code : "HTTP_" + status;
    return [rejected ? "rejected" : "error", code];
  }
  return contract.valid(body, account, quantity) ? ["success", ""] : ["error", "INVALID_BODY"];
}

export default function () {
  try {
    const account = accounts[__VU - 1];
    const headers = { "Content-Type": "application/json" };
    if (__ENV.URL.includes("/api/cart")) headers.Authorization = "Bearer " + account.token;
    const url = __ENV.URL.replace("{cartItemId}", String(account.itemId));
    const quantity = 1 + (__ITER % 2);
    let body = null;
    if (__ENV.METHOD === "POST") {
      body = JSON.stringify({ email: account.email, password: "ByteMeDemo!2026" });
    }
    if (__ENV.METHOD === "PUT") body = JSON.stringify({ quantity });
    const response = http.request(__ENV.METHOD, url, body, { headers, tags: { name: __ENV.URL } });
    const [outcome, code] = classify(response, account, quantity);
    // One check per request. k6 aggregates each distinct name across all VUs.
    check(response, { [outcome + "|" + response.status + "|" + code]: () => outcome === "success" });
    if (outcome === "success") successfulLatency.add(response.timings.duration);
  } catch (error) {
    exec.test.abort("Workload execution failed: " + error.message);
  }
  sleep(0.1);
}

function latency(values, prefix) {
  return {
    [prefix + "p50_ms"]: values ? values.med : null,
    [prefix + "p90_ms"]: values ? values["p(90)"] : null,
    [prefix + "p95_ms"]: values ? values["p(95)"] : null,
    [prefix + "p99_ms"]: values ? values["p(99)"] : null,
    [prefix + "max_ms"]: values ? values.max : null,
  };
}

export function handleSummary(data) {
  const metrics = data.metrics;
  const totals = { success: 0, rejected: 0, error: 0 };
  const statuses = Object.create(null);
  const codes = Object.create(null);
  for (const entry of data.root_group.checks) {
    const [outcome, status, code] = entry.name.split("|");
    const n = entry.passes + entry.fails;
    totals[outcome] += n;
    statuses[status] = (statuses[status] || 0) + n;
    if (code) codes[code] = (codes[code] || 0) + n;
  }
  const requests = metrics.http_reqs.values.count;
  const rps = metrics.http_reqs.values.rate;
  const result = {
    requests, rps,
    successful_requests: totals.success,
    successful_rps: rps * totals.success / requests,
    rejected_requests: totals.rejected,
    error_requests: totals.error,
    failed: metrics.http_req_failed.values.rate,
    check_rate: metrics.checks.values.rate,
    status_counts: statuses,
    error_code_counts: codes,
    ...latency(metrics.http_req_duration.values, ""),
    ...latency(totals.success ? metrics.successful_duration.values : null, "successful_"),
  };
  return { stdout: JSON.stringify(result) };
}
