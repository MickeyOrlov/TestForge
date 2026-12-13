import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';

// A capacity staircase for forge.load.capacity. Run only against an explicitly selected, owned
// environment: its purpose is to push the target past what it can serve.
//
// Open model: arrivals are scheduled by the clock (ramping-arrival-rate), so a slow target is not
// quietly offered less load. Each step ramps to its rate and then holds it. Samples taken while the
// rate holds are tagged step:<rate>; samples on a ramp are tagged step:ramp and belong to no step.
// k6 exports a sub-metric only when a threshold names it, so every step gets four no-op thresholds.
// The service level is not a threshold here: TestForge reads it from forge.load.capacity
// (max-p95-millis, max-error-rate, min-delivered, required-rate) and names the last step that held it.
//
// The step plan comes from forge.load.capacity alone: TestForge passes rates and step-hold as
// TESTFORGE_LOAD_STEP_RATES ("25,50,100") and TESTFORGE_LOAD_STEP_HOLD_SECONDS ("25"), so the
// schedule and the arithmetic cannot disagree. Script parameters (forge.load.environment):
// CAPACITY_RAMP_SECONDS 5, CAPACITY_PATH "/health", CAPACITY_MAX_VUS 300.
if (!__ENV.TESTFORGE_LOAD_STEP_RATES || !__ENV.TESTFORGE_LOAD_STEP_HOLD_SECONDS) {
  throw new Error('Run through forge.load.capacity: it passes the step rates and hold');
}
const rates = __ENV.TESTFORGE_LOAD_STEP_RATES.split(',').map(Number);
const ramp = Number(__ENV.CAPACITY_RAMP_SECONDS || 5);
const hold = Number(__ENV.TESTFORGE_LOAD_STEP_HOLD_SECONDS);
const SCENARIO = 'capacity';

const thresholds = {};
for (const rate of rates) {
  const tags = `{scenario:${SCENARIO},step:${rate}}`;
  thresholds[`iterations${tags}`] = ['count>=0'];
  thresholds[`http_reqs${tags}`] = ['count>=0'];
  thresholds[`http_req_duration${tags}`] = ['max>=0'];
  thresholds[`http_req_failed${tags}`] = ['rate>=0'];
}

export const options = {
  scenarios: {
    [SCENARIO]: {
      executor: 'ramping-arrival-rate',
      startRate: 0,
      timeUnit: '1s',
      // VUs needed = rate × response time. When they run out, k6 drops arrivals and says so
      // (dropped_iterations); the report marks those steps as under-delivered.
      preAllocatedVUs: Math.min(Math.max(...rates), Number(__ENV.CAPACITY_MAX_VUS || 300)),
      maxVUs: Number(__ENV.CAPACITY_MAX_VUS || 300),
      stages: rates.flatMap((rate) => [
        { target: rate, duration: `${ramp}s` },
        { target: rate, duration: `${hold}s` },
      ]),
    },
  },
  thresholds,
};

function currentStep() {
  const elapsed = (Date.now() - exec.scenario.startTime) / 1000;
  const index = Math.floor(elapsed / (ramp + hold));
  if (index >= rates.length) return 'after';
  return elapsed - index * (ramp + hold) < ramp ? 'ramp' : String(rates[index]);
}

export default function () {
  exec.vu.metrics.tags.step = currentStep();
  const response = http.get(__ENV.TESTFORGE_LOAD_BASE_URL + (__ENV.CAPACITY_PATH || '/health'), {
    tags: { name: 'capacity target' },
    headers: { 'X-Test-Run': __ENV.TESTFORGE_LOAD_RUN_ID },
  });
  check(response, { 'status 2xx': (r) => r.status >= 200 && r.status < 300 });
}

export function handleSummary(data) {
  return { [__ENV.TESTFORGE_LOAD_SUMMARY]: JSON.stringify(data) };
}
