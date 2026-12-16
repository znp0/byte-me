import { SharedArray } from "k6/data";
import exec from "k6/execution";
import http from "k6/http";
import { Trend } from "k6/metrics";
import { check, sleep } from "k6";

export const workload = JSON.parse(__ENV.WORKLOAD);
const arrival = __ENV.EXECUTOR === "constant-arrival-rate";
const mixed = __ENV.API === "mixed";
const duration = __ENV.DURATION;
const accounts = new SharedArray("accounts", () => JSON.parse(open(__ENV.ACCOUNTS_FILE)));
const required = Object.values(workload).reduce((n, spec) => n + spec.vus, 0);
if (accounts.length < required) throw new Error("Each VU needs its own account");
const successfulLatency = new Trend("successful_duration", true);

export function scenario(spec, apiName = __ENV.API) {
  if (apiName === "checkout") {
    return { executor: "per-vu-iterations", vus: spec.vus, iterations: 1, maxDuration: duration };
  }
  if (!arrival) return { executor: "constant-vus", vus: spec.vus, duration };
  return {
    executor: "constant-arrival-rate", rate: spec.target, timeUnit: "1s",
    preAllocatedVUs: spec.vus, maxVUs: spec.vus, duration,
  };
}

export function thresholds(tag, apiName = __ENV.API) {
  const limits = {
    ["http_req_duration" + tag]: ["p(95)<500", "p(99)<1200"],
    ["http_req_failed" + tag]: ["rate<0.01"],
    ["checks" + tag]: ["rate>0.99"],
  };
  // k6 exposes tagged submetrics in handleSummary only when thresholds reference them.
  if (tag) {
    limits["http_reqs" + tag] = ["count>0"];
    limits["successful_duration" + tag] = ["max>=0"];
  }
  if (arrival && apiName !== "checkout") limits["dropped_iterations" + tag] = ["count==0"];
  return limits;
}

export const baseOptions = {
  maxRedirects: 0,
  summaryTrendStats: ["med", "p(90)", "p(95)", "p(99)", "max"],
};
const single = workload[__ENV.API];
export const options = mixed ? {} : {
  ...baseOptions,
  ...(arrival || __ENV.API === "checkout" ? { scenarios: { single: scenario(single) } } : { vus: single.vus, duration }),
  thresholds: thresholds(""),
};

function validFood(food) {
  return food && Number.isInteger(food.id) && food.status === "ACTIVE" &&
    typeof food.name === "string" && food.name.trim().length > 0 &&
    typeof food.price === "number" && food.price > 0 &&
    Number.isInteger(food.stockQuantity) && food.stockQuantity >= 0;
}

function validList(body, account, quantity, expectedFoods) {
  return Array.isArray(body) && body.length === expectedFoods.length &&
    body.every((food, i) => validFood(food) && food.id === expectedFoods[i]);
}

function validCart(body, account, quantity, expectedFoods) {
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

function validPage(body, account, quantity, expected) {
  return body && body.page === expected.page && body.size === expected.size &&
    body.totalElements === expected.totalElements && Array.isArray(body.content) &&
    body.content.length === expected.content.length && body.content.every((order, i) => {
      const [id, user, status, type] = expected.content[i];
      return order && order.id === id && order.userId === user && order.status === status &&
        order.orderType === type && Array.isArray(order.items) && order.items.length > 0 && order.items.every(item => item && item.quantity > 0 && item.unitPrice > 0) &&
        order.totalAmount === order.items.reduce((sum, item) => sum + item.unitPrice * item.quantity, 0);
    });
}

function validCheckout(body, account) {
  if (!body || !Number.isSafeInteger(body.id) || body.id < 1 || body.userId !== account.userId ||
      body.status !== "PENDING" || body.orderType !== "DINE_IN" || body.tableNumber !== "A" ||
      body.paymentMethod !== "CASH" || !Array.isArray(body.items) ||
      body.items.length !== account.items.length) return false;
  const items = new Map(body.items.map(item => [item && item.foodId, item]));
  return account.items.every(([foodId, qty]) => {
    const item = items.get(foodId);
    return item && item.foodName === "Benchmark food " + foodId && item.unitPrice === 50000 &&
      item.quantity === qty && item.lineTotal === 50000 * qty;
  }) && body.totalAmount === account.items.reduce((sum, [, qty]) => sum + qty * 50000, 0);
}

const employeeToken = __ENV.API === "orders" ? open(__ENV.EMPLOYEE_TOKEN_FILE) : null;
const contracts = {
  checkout: { statuses: [201], valid: validCheckout },
  orders: { statuses: [200], valid: validPage },
  foods: { statuses: [200], valid: validList },
  search: { statuses: [200], valid: validList },
  cart: { statuses: [200], valid: (body, account, _, foods) => validCart(body, account, 2, foods) },
  login: { statuses: [200], valid: validLogin },
  cart_write: { statuses: [200], valid: validCart },
};

function classify(response, account, quantity, api) {
  const contract = contracts[api];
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
  const expected = api === "cart" && account.items
    ? account.items.map(([foodId]) => foodId) : workload[api].expected;
  return contract.valid(body, account, quantity, expected) ? ["success", "", body.id] : ["error", "INVALID_BODY"];
}

export default function () {
  request(__ENV.API);
}

export function request(api) {
  try {
    const { url, method } = workload[api];
    const shared = api === "cart_write" && __ENV.CART_MODE === "shared";
    const account = accounts[shared ? 0 : exec.vu.idInTest - 1];
    const headers = { "Content-Type": "application/json" };
    if (api === "orders") headers.Authorization = "Bearer " + employeeToken;
    if (api === "checkout" || url.includes("/api/cart")) headers.Authorization = "Bearer " + account.token;
    const endpoint = url.replace("{cartItemId}", String(account.itemId));
    const quantity = 1 + (__ITER % 2);
    let body = null;
    if (api === "checkout") {
      body = JSON.stringify({ orderType: "DINE_IN", tableNumber: "A", paymentMethod: "CASH" });
    } else if (method === "POST") {
      body = JSON.stringify({ email: account.email, password: "ByteMeDemo!2026" });
    }
    if (method === "PUT") body = JSON.stringify({ quantity });
    const response = http.request(method, endpoint, body, {
      headers, tags: { name: url }, responseCallback: http.expectedStatuses(...contracts[api].statuses),
    });
    const [outcome, code, orderId] = classify(response, account, quantity, api);
    // One check per request. k6 aggregates each distinct name across all VUs.
    const receipt = api === "checkout" ? "|" + account.userId + "|" + (orderId || "") : "";
    check(response, { [api + "|" + outcome + "|" + response.status + "|" + code + receipt]: () => outcome === "success" });
    if (outcome === "success") successfulLatency.add(response.timings.duration);
  } catch (error) {
    exec.test.abort("Workload execution failed: " + error.message);
  }
  if (!arrival && api !== "checkout") sleep(0.1);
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
  return { stdout: JSON.stringify(summary(data, __ENV.API)) };
}

export function summary(data, api) {
  const tag = mixed ? "{scenario:" + api + "}" : "";
  const values = name => data.metrics[name + tag].values;
  const totals = { success: 0, rejected: 0, error: 0 };
  const statuses = Object.create(null);
  const codes = Object.create(null);
  const receipts = [];
  for (const entry of data.root_group.checks) {
    const [name, outcome, status, code, user, order] = entry.name.split("|");
    if (name !== api) continue;
    const n = entry.passes + entry.fails;
    if (api === "checkout") receipts.push({ user: Number(user), order: Number(order), count: n });
    totals[outcome] += n;
    statuses[status] = (statuses[status] || 0) + n;
    if (code) codes[code] = (codes[code] || 0) + n;
  }
  const requests = values("http_reqs").count;
  const rps = values("http_reqs").rate;
  const isArrival = arrival && api !== "checkout";
  const dropped = isArrival && data.metrics["dropped_iterations" + tag]
    ? values("dropped_iterations").count : 0;
  return {
    ...(api === "checkout" ? { receipts } : {}),
    thresholds_passed: Object.keys(thresholds(tag, api)).every(key =>
      Object.values(data.metrics[key].thresholds).every(limit => limit.ok)),
    dropped_iterations: dropped,
    requests, rps,
    successful_requests: totals.success,
    successful_rps: rps * totals.success / requests,
    rejected_requests: totals.rejected,
    error_requests: totals.error,
    failed: values("http_req_failed").rate,
    check_rate: values("checks").rate,
    status_counts: statuses,
    error_code_counts: codes,
    ...latency(values("http_req_duration"), ""),
    ...latency(totals.success ? values("successful_duration") : null, "successful_"),
  };
}
