// k6 benchmark for Statehelm: transitions/sec and StartExecution-to-SUCCEEDED latency.
// Closed loop: each VU starts an execution, polls DescribeExecution until it leaves RUNNING, repeats.
// Two scenarios run back to back: a Pass-only machine (5 Pass states) and a Task machine (Pass, Task, Pass).
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend, Counter } from 'k6/metrics';

const ENDPOINT = __ENV.ENDPOINT || 'http://127.0.0.1:8080';
const STUB = __ENV.STUB_URL || 'http://127.0.0.1:18199/task';
const VUS = parseInt(__ENV.VUS || '32');
const DURATION = __ENV.DURATION || '30s';
const POLL_MS = parseInt(__ENV.POLL_MS || '25');

const passLatency = new Trend('e2e_pass_ms', true);
const taskLatency = new Trend('e2e_task_ms', true);
const passTransitions = new Counter('transitions_pass');
const taskTransitions = new Counter('transitions_task');
const failures = new Counter('execution_failures');

export const options = {
  scenarios: {
    pass_only: { executor: 'constant-vus', vus: VUS, duration: DURATION, exec: 'passOnly', gracefulStop: '30s' },
    task: { executor: 'constant-vus', vus: VUS, duration: DURATION, exec: 'taskMachine',
            startTime: `${parseInt(DURATION) + 40}s`, gracefulStop: '30s' },
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const HEADERS = (target) => ({ headers: { 'Content-Type': 'application/x-amz-json-1.0', 'X-Amz-Target': `AWSStepFunctions.${target}` } });
const call = (target, body) => http.post(`${ENDPOINT}/`, JSON.stringify(body), HEADERS(target));

const passDef = {
  StartAt: 'S1',
  States: {
    S1: { Type: 'Pass', Next: 'S2' }, S2: { Type: 'Pass', Next: 'S3' }, S3: { Type: 'Pass', Next: 'S4' },
    S4: { Type: 'Pass', Next: 'S5' }, S5: { Type: 'Pass', End: true },
  },
};
const taskDef = {
  StartAt: 'In',
  States: {
    In: { Type: 'Pass', Next: 'Call' },
    Call: { Type: 'Task', Resource: STUB, ResultPath: '$.r', Next: 'Out' },
    Out: { Type: 'Pass', End: true },
  },
};

export function setup() {
  const suffix = Date.now();
  const create = (name, def) => {
    const r = call('CreateStateMachine', { name: `${name}-${suffix}`, definition: JSON.stringify(def), roleArn: 'arn:aws:iam::123456789012:role/bench' });
    if (r.status !== 200) throw new Error(`CreateStateMachine failed: ${r.status} ${r.body}`);
    return r.json('stateMachineArn');
  };
  return { pass: create('bench-pass', passDef), task: create('bench-task', taskDef) };
}

function runOne(arn, trend, counter, transitions) {
  const t0 = Date.now();
  const s = call('StartExecution', { stateMachineArn: arn, input: '{}' });
  if (!check(s, { 'start 200': (r) => r.status === 200 })) { failures.add(1); return; }
  const execArn = s.json('executionArn');
  for (let i = 0; i < 4000; i++) {
    const d = call('DescribeExecution', { executionArn: execArn });
    const st = d.json('status');
    if (st !== 'RUNNING') {
      if (st === 'SUCCEEDED') { trend.add(Date.now() - t0); counter.add(transitions); } else { failures.add(1); }
      return;
    }
    sleep(POLL_MS / 1000);
  }
  failures.add(1);
}

export function passOnly(data) { runOne(data.pass, passLatency, passTransitions, 5); }
export function taskMachine(data) { runOne(data.task, taskLatency, taskTransitions, 3); }

export function handleSummary(data) {
  const secs = parseInt(DURATION);
  const m = data.metrics;
  const out = {
    vus: VUS, duration_per_scenario: DURATION,
    pass_only: { executions: (m.transitions_pass ? m.transitions_pass.values.count : 0) / 5, transitions_per_sec: (m.transitions_pass ? m.transitions_pass.values.count : 0) / secs, e2e_ms: m.e2e_pass_ms ? m.e2e_pass_ms.values : null },
    task: { executions: (m.transitions_task ? m.transitions_task.values.count : 0) / 3, transitions_per_sec: (m.transitions_task ? m.transitions_task.values.count : 0) / secs, e2e_ms: m.e2e_task_ms ? m.e2e_task_ms.values : null },
    failures: m.execution_failures ? m.execution_failures.values.count : 0,
  };
  return { 'results/k6-summary.json': JSON.stringify(out, null, 2), stdout: JSON.stringify(out, null, 2) + '\n' };
}
