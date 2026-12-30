import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { NodeBody } from '../components/StateNode';
import { deriveRunState, type HistoryEvent } from '../events';

const ev = (type: string, details: object = {}): HistoryEvent => ({
  type,
  [`${type.charAt(0).toLowerCase()}${type.slice(1)}EventDetails`]: details,
});
/** State events as the server sends them: one details field shared by all state types. */
const stateEv = (type: string, key: string, details: { name: string; input?: string; output?: string }): HistoryEvent => ({ type, stateName: details.name, [key]: details });

const entered = (kind: string, name: string, input: object = {}) => stateEv(`${kind}StateEntered`, 'stateEnteredEventDetails', { name, input: JSON.stringify(input) });
const exited = (kind: string, name: string, output: object = {}) => stateEv(`${kind}StateExited`, 'stateExitedEventDetails', { name, output: JSON.stringify(output) });

function Machine({ events, names }: { events: HistoryEvent[]; names: string[] }) {
  const run = deriveRunState(events);
  return <>{names.map((n) => <NodeBody key={n} name={n} stateType="Task" status={run.status[n] ?? 'idle'} />)}</>;
}

const names = ['Start', 'Route', 'Pay', 'Fallback', 'Done'];
const status = (n: string) => screen.getByTestId(`node-${n}`).getAttribute('data-status');

describe('node coloring from events', () => {
  it('mid-run: finished states green, current blue, rest idle', () => {
    const events = [
      ev('ExecutionStarted'), entered('Pass', 'Start'), exited('Pass', 'Start'),
      entered('Choice', 'Route'), exited('Choice', 'Route'), entered('Task', 'Pay'),
    ];
    render(<Machine events={events} names={names} />);
    expect(names.map(status)).toEqual(['succeeded', 'succeeded', 'running', 'idle', 'idle']);
    expect(screen.getByTestId('node-Pay').textContent).toContain('Running');
  });

  it('caught failure goes red then continues; run ends green', () => {
    const events = [
      ev('ExecutionStarted'), entered('Task', 'Pay'), ev('TaskFailed', { error: 'Boom' }),
      exited('Task', 'Pay'), entered('Task', 'Fallback'), exited('Task', 'Fallback'),
      entered('Succeed', 'Done'), exited('Succeed', 'Done'), ev('ExecutionSucceeded'),
    ];
    const mid = deriveRunState(events.slice(0, 3));
    expect(mid.status.Pay).toBe('failed');
    render(<Machine events={events} names={names} />);
    expect(names.map(status)).toEqual(['idle', 'idle', 'caught', 'succeeded', 'succeeded']);
    expect(deriveRunState(events).execution).toBe('SUCCEEDED');
  });

  it('uncaught failure marks the open state failed and the execution failed', () => {
    const events = [ev('ExecutionStarted'), entered('Task', 'Pay'), ev('TaskFailed', {}), ev('ExecutionFailed', { error: 'E' })];
    render(<Machine events={events} names={names} />);
    expect(status('Pay')).toBe('failed');
    expect(screen.getByTestId('node-Pay').textContent).toContain('Failed');
    expect(deriveRunState(events).execution).toBe('FAILED');
  });

  it('a failure in one parallel branch marks the state the stream names, not the last one entered', () => {
    const run = deriveRunState([
      entered('Parallel', 'Fan'), entered('Task', 'Boom'), entered('Task', 'Slow'),
      { ...ev('TaskFailed', { resourceType: 'http', resource: 'https://x.test', error: 'E' }), stateName: 'Boom' },
    ]);
    expect(run.status).toEqual({ Fan: 'running', Boom: 'failed', Slow: 'running' });
  });

  it('captures input and output per state', () => {
    const run = deriveRunState([entered('Pass', 'Start', { a: 1 }), exited('Pass', 'Start', { a: 1, b: 2 })]);
    expect(run.io.Start).toEqual({ input: { a: 1 }, output: { a: 1, b: 2 } });
  });
});
