// Dev mock of the Statehelm API: AWS JSON RPC on POST / plus the SSE stream described in docs/architecture.md (SSE event stream).
// Usage: node mock/server.mjs   (PORT, default 8080). Start input may include "_stepMs" to pace events.
import http from 'node:http';

const PORT = Number(process.env.PORT ?? 8080);
const ACCOUNT = 'arn:aws:states:us-east-1:000000000000';

const machines = {
  'choice-demo': {
    StartAt: 'Validate',
    States: {
      Validate: { Type: 'Pass', Next: 'Route' },
      Route: {
        Type: 'Choice',
        Choices: [
          { Variable: '$.amount', NumericGreaterThan: 1000, Next: 'Reject' },
          { Variable: '$.amount', NumericGreaterThan: 100, Next: 'Approve' },
        ],
        Default: 'AutoApprove',
      },
      Approve: { Type: 'Task', Resource: 'http://localhost/demo/echo', Next: 'Done', Catch: [{ ErrorEquals: ['States.ALL'], Next: 'Fallback' }] },
      AutoApprove: { Type: 'Pass', Result: { approved: true, by: 'auto' }, ResultPath: '$.decision', Next: 'Done' },
      Fallback: { Type: 'Pass', Result: { approved: false, reason: 'manual review' }, ResultPath: '$.decision', Next: 'Done' },
      Reject: { Type: 'Fail', Error: 'AmountTooLarge', Cause: 'Amount exceeds limit' },
      Done: { Type: 'Succeed' },
    },
  },
  'parallel-demo': {
    StartAt: 'Fanout',
    States: {
      Fanout: {
        Type: 'Parallel', Next: 'Merge',
        Branches: [
          { StartAt: 'Email', States: { Email: { Type: 'Task', Resource: 'http://localhost/demo/echo', End: true } } },
          { StartAt: 'Audit', States: { Audit: { Type: 'Task', Resource: 'http://localhost/demo/delay/200', Next: 'Log' }, Log: { Type: 'Pass', End: true } } },
        ],
      },
      Merge: { Type: 'Pass', Next: 'Done' },
      Done: { Type: 'Succeed' },
    },
  },
  'map-demo': {
    StartAt: 'EachItem',
    States: {
      EachItem: {
        Type: 'Map', ItemsPath: '$.items', End: true,
        ItemProcessor: { StartAt: 'Process', States: { Process: { Type: 'Task', Resource: 'http://localhost/demo/echo', Catch: [{ ErrorEquals: ['States.ALL'], Next: 'Skip' }], End: true }, Skip: { Type: 'Pass', End: true } } },
      },
    },
  },
};

const sm = (name) => `${ACCOUNT}:stateMachine:${name}`;
/** @type {Map<string, {name, machine, status, startDate, events: object[], listeners: Set<Function>, done: boolean}>} */
const executions = new Map();

const lowerFirst = (s) => s[0].toLowerCase() + s.slice(1);
/** AWS shares one details field between all state types. */
const detailsKey = (type) => `${lowerFirst(type.replace(/^[A-Za-z]+(State(?:Entered|Exited))$/, '$1'))}EventDetails`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function emit(exec, type, details, stateName = details.name) {
  const ev = { id: exec.events.length + 1, previousEventId: exec.events.length, type, timestamp: Date.now() / 1000, [detailsKey(type)]: details, stateName };
  exec.events.push(ev);
  for (const l of exec.listeners) l(ev);
}

function matches(rule, input) {
  const v = rule.Variable?.startsWith('$.') ? input[rule.Variable.slice(2)] : undefined;
  if ('NumericGreaterThan' in rule) return v > rule.NumericGreaterThan;
  if ('NumericLessThan' in rule) return v < rule.NumericLessThan;
  if ('StringEquals' in rule) return v === rule.StringEquals;
  return false;
}

/** Tiny interpreter: emits history events for the supported state types. */
async function runScope(exec, scope, input, stepMs) {
  let name = scope.StartAt;
  let data = input;
  while (name) {
    const s = scope.States[name];
    const kind = s.Type;
    emit(exec, `${kind}StateEntered`, { name, input: JSON.stringify(data) });
    await sleep(stepMs);
    let next = s.Next;
    let out = data;
    if (kind === 'Pass' && s.Result) out = s.ResultPath === '$.decision' ? { ...data, decision: s.Result } : s.Result;
    if (kind === 'Task') {
      if (data.failAt === name || data.failAt === '*') {
        emit(exec, 'TaskFailed', { resourceType: 'http', resource: s.Resource, error: 'DemoError', cause: 'Forced failure' }, name);
        await sleep(stepMs);
        const c = s.Catch?.[0];
        if (!c) { emit(exec, 'ExecutionFailed', { error: 'DemoError', cause: 'Forced failure' }); return { failed: true }; }
        out = { ...data, error: 'DemoError' };
        next = c.Next;
      } else out = { ...data, [`${name.toLowerCase()}Result`]: 'ok' };
    }
    if (kind === 'Choice') {
      const rule = s.Choices.find((r) => matches(r, data));
      next = rule ? rule.Next : s.Default;
    }
    if (kind === 'Parallel') {
      const results = [];
      for (const b of s.Branches) { const r = await runScope(exec, b, data, stepMs); if (r.failed) return r; results.push(r.output); }
      out = results;
    }
    if (kind === 'Map') {
      const items = Array.isArray(data.items) ? data.items : [1, 2];
      const results = [];
      for (const it of items) { const r = await runScope(exec, s.ItemProcessor, { item: it, failAt: data.failAt }, stepMs); if (r.failed) return r; results.push(r.output); }
      out = results;
    }
    if (kind === 'Fail') {
      emit(exec, 'ExecutionFailed', { error: s.Error, cause: s.Cause });
      return { failed: true };
    }
    emit(exec, `${kind}StateExited`, { name, output: JSON.stringify(out) });
    data = out;
    if (kind === 'Succeed' || s.End) break;
    name = next;
  }
  return { output: data };
}

async function runExecution(exec, input) {
  const stepMs = Number(input._stepMs ?? 700);
  emit(exec, 'ExecutionStarted', { input: JSON.stringify(input) });
  const r = await runScope(exec, machines[exec.machine], input, stepMs);
  if (!r.failed) emit(exec, 'ExecutionSucceeded', { output: JSON.stringify(r.output) });
  exec.status = r.failed ? 'FAILED' : 'SUCCEEDED';
  exec.done = true;
  for (const l of exec.listeners) l(null);
}

function start(machine, input, name = `run-${executions.size + 1}`) {
  const arn = `${ACCOUNT}:execution:${machine}:${name}`;
  const exec = { name, machine, status: 'RUNNING', startDate: Date.now() / 1000, events: [], listeners: new Set(), done: false };
  executions.set(arn, exec);
  runExecution(exec, input);
  return arn;
}

function sse(res, name, data, id) {
  res.write(`${id ? `id: ${id}\n` : ''}event: ${name}\ndata: ${JSON.stringify(data)}\n\n`);
}

function handleSse(req, res, arn) {
  const exec = executions.get(arn);
  if (!exec) { res.writeHead(404).end(); return; }
  res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache', Connection: 'keep-alive' });
  sse(res, 'connected', {});
  const send = (ev) => {
    if (ev) return sse(res, ev.type, ev, ev.id);
    sse(res, 'end', { status: exec.status, output: null, error: null, cause: null });
    res.end();
  };
  exec.events.forEach(send);          // replay history
  if (exec.done) { send(null); return; }
  exec.listeners.add(send);
  req.on('close', () => exec.listeners.delete(send));
}

function rpc(action, body) {
  switch (action) {
    case 'ListStateMachines':
      return { stateMachines: Object.keys(machines).map((n) => ({ stateMachineArn: sm(n), name: n, type: 'STANDARD', creationDate: 1.7e9 })) };
    case 'DescribeStateMachine': {
      const name = body.stateMachineArn.split(':').pop();
      if (!machines[name]) throw Object.assign(new Error('State Machine Does Not Exist'), { type: 'StateMachineDoesNotExist' });
      return { stateMachineArn: body.stateMachineArn, name, definition: JSON.stringify(machines[name]), status: 'ACTIVE', type: 'STANDARD' };
    }
    case 'StartExecution': {
      const name = body.stateMachineArn.split(':').pop();
      let input;
      try { input = JSON.parse(body.input ?? '{}'); } catch { throw Object.assign(new Error('Invalid input'), { type: 'InvalidExecutionInput' }); }
      return { executionArn: start(name, input), startDate: Date.now() / 1000 };
    }
    case 'ListExecutions': {
      const name = body.stateMachineArn.split(':').pop();
      const executionsOut = [...executions.entries()].filter(([, e]) => e.machine === name).reverse()
        .map(([arn, e]) => ({ executionArn: arn, name: e.name, status: e.status, startDate: e.startDate }));
      return { executions: executionsOut };
    }
    default:
      throw Object.assign(new Error(`Unsupported: ${action}`), { type: 'UnknownOperationException' });
  }
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://x');
  const m = url.pathname.match(/^\/api\/executions\/(.+)\/events$/);
  if (req.method === 'GET' && m) return handleSse(req, res, decodeURIComponent(m[1]));
  if (req.method === 'POST' && url.pathname === '/') {
    let raw = '';
    req.on('data', (c) => (raw += c));
    req.on('end', () => {
      const action = String(req.headers['x-amz-target'] ?? '').split('.').pop();
      try {
        const out = rpc(action, raw ? JSON.parse(raw) : {});
        res.writeHead(200, { 'Content-Type': 'application/x-amz-json-1.0' }).end(JSON.stringify(out));
      } catch (e) {
        res.writeHead(400, { 'Content-Type': 'application/x-amz-json-1.0' }).end(JSON.stringify({ __type: e.type ?? 'InternalFailure', message: e.message }));
      }
    });
    return;
  }
  res.writeHead(404).end();
});

// Seed finished runs so the lists are not empty.
start('choice-demo', { amount: 50, _stepMs: 0 }, 'seed-auto');
start('choice-demo', { amount: 150, failAt: 'Approve', _stepMs: 0 }, 'seed-caught');
start('parallel-demo', { _stepMs: 0 }, 'seed-parallel');

server.listen(PORT, () => console.log(`statehelm mock listening on http://localhost:${PORT}`));
