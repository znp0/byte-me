import http from "k6/http";
import { check, sleep, group } from "k6";

export const options = {
  stages: [
    { duration: "30s", target: 50 },
    { duration: "1m",  target: 200 },
    { duration: "1m",  target: 500 },
    { duration: "30s", target: 0 },
  ],
  thresholds: {
    http_req_duration: ["p(95)<500", "p(99)<1200"],
    http_req_failed: ["rate<0.01"],
  },
};

const BASE_URL = "http://localhost:8080";

export function setup() {
  const res = http.post(`${BASE_URL}/api/auth/token`, JSON.stringify({
    email: "an.customer@byteme.example",
    password: "ByteMeDemo!2026"
  }), { headers: { "Content-Type": "application/json" } });
  return { token: res.status === 200 ? JSON.parse(res.body).accessToken : null };
}

export default function (data) {
  group("Public Endpoints (Catalog & Search)", function () {
    const resFoods = http.get(`${BASE_URL}/api/foods`);
    check(resFoods, { "GET /api/foods status is 200": (r) => r.status === 200 });
    
    const resSearch = http.get(`${BASE_URL}/api/foods/search?q=ph%E1%BB%9F`);
    check(resSearch, { "GET /api/foods/search status is 200": (r) => r.status === 200 });
  });

  if (data.token) {
    group("Protected Endpoints (Cart)", function () {
      const resCart = http.get(`${BASE_URL}/api/cart`, {
        headers: { Authorization: `Bearer ${data.token}` }
      });
      check(resCart, { "GET /api/cart status is 200": (r) => r.status === 200 });
    });
  }

  group("Auth Token Generation", function () {
    const resToken = http.post(`${BASE_URL}/api/auth/token`, JSON.stringify({
      email: "binh.customer@byteme.example",
      password: "ByteMeDemo!2026"
    }), { headers: { "Content-Type": "application/json" } });
    check(resToken, { "POST /api/auth/token status is 200": (r) => r.status === 200 });
  });

  sleep(0.1);
}
