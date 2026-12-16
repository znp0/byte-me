import exec from "k6/execution";
import { baseOptions, request, scenario, summary, thresholds, workload } from "./load.js";

// Each API has its own VU pool or arrival schedule, including when Login saturates.
export const options = { ...baseOptions, scenarios: {}, thresholds: {} };
for (const [api, spec] of Object.entries(workload)) {
  options.scenarios[api] = scenario(spec, api);
  Object.assign(options.thresholds, thresholds("{scenario:" + api + "}", api));
}

export default function () {
  request(exec.scenario.name);
}

export function handleSummary(data) {
  const results = {};
  for (const api of Object.keys(workload)) results[api] = summary(data, api);
  return { stdout: JSON.stringify(results) };
}
