/** Turns an execution event sequence into per-state run status and Input/Output. */

export type RunStatus = 'idle' | 'running' | 'succeeded' | 'failed' | 'caught';
export type ExecStatus = 'CONNECTING' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'TIMED_OUT' | 'ABORTED';

export interface HistoryEvent {
  id?: number | string;
  previousEventId?: number | string;
  type: string;
  timestamp?: string | number;
  /** Added by the SSE stream: AWS failure events do not say which state failed. */
  stateName?: string;
  [detailsKey: string]: unknown;
}

export interface StateIo {
  input?: unknown;
  output?: unknown;
}

export interface RunState {
  status: Record<string, RunStatus>;
  io: Record<string, StateIo>;
  execution: ExecStatus;
  /** States entered but not yet exited, oldest first. */
  open: string[];
}

export const initialRunState = (): RunState => ({ status: {}, io: {}, execution: 'CONNECTING', open: [] });

/** Every history event type this UI listens for on the SSE stream. */
export const STATE_KINDS = ['Task', 'Pass', 'Wait', 'Choice', 'Succeed', 'Fail', 'Parallel', 'Map'] as const;
export const KNOWN_EVENT_TYPES: string[] = [
  ...STATE_KINDS.flatMap((k) => [`${k}StateEntered`, `${k}StateExited`]),
  'TaskFailed', 'TaskTimedOut', 'TaskSucceeded', 'TaskScheduled', 'TaskStarted',
  'ExecutionStarted', 'ExecutionSucceeded', 'ExecutionFailed', 'ExecutionAborted', 'ExecutionTimedOut',
  'MapIterationStarted', 'MapIterationSucceeded', 'MapIterationFailed',
  'ParallelStateStarted', 'ParallelStateSucceeded', 'ParallelStateFailed', 'MapStateFailed',
  'WaitStateStarted', 'WaitStateCompleted',
];

const lowerFirst = (s: string) => s.charAt(0).toLowerCase() + s.slice(1);

/** AWS shares one details field between all state types, e.g. `stateEnteredEventDetails`. */
const detailsKey = (type: string) =>
  isEntered(type) ? 'stateEnteredEventDetails' : isExited(type) ? 'stateExitedEventDetails' : `${lowerFirst(type)}EventDetails`;

/** Details object for an event, e.g. `taskFailedEventDetails`. */
export function detailsOf(event: HistoryEvent): Record<string, unknown> {
  const d = event[detailsKey(event.type)];
  return typeof d === 'object' && d !== null ? (d as Record<string, unknown>) : {};
}

/** Name of the state an event belongs to, if any. */
export function stateNameOf(event: HistoryEvent): string | undefined {
  const name = event.stateName ?? detailsOf(event).name;
  return typeof name === 'string' ? name : undefined;
}

/** Parses AWS-style JSON-string payloads; leaves everything else untouched. */
export function parsePayload(value: unknown): unknown {
  if (typeof value !== 'string') return value;
  try {
    return JSON.parse(value);
  } catch {
    return value;
  }
}

const isEntered = (t: string) => t.endsWith('StateEntered');
const isExited = (t: string) => t.endsWith('StateExited');
const isStateFailure = (t: string) => t.endsWith('Failed') && !t.startsWith('Execution') && !t.startsWith('Map') && !t.startsWith('Parallel') || t === 'TaskTimedOut';

/** Folds one event into the run state (pure). */
export function applyEvent(prev: RunState, event: HistoryEvent): RunState {
  const state: RunState = { status: { ...prev.status }, io: { ...prev.io }, execution: prev.execution, open: [...prev.open] };
  const d = detailsOf(event);
  const name = stateNameOf(event);
  const t = event.type;

  if (isEntered(t) && name) {
    state.status[name] = 'running';
    state.io[name] = { ...state.io[name], input: parsePayload(d.input), output: undefined };
    state.open = [...state.open.filter((n) => n !== name), name];
  } else if (isExited(t) && name) {
    state.status[name] = state.status[name] === 'failed' ? 'caught' : 'succeeded';
    state.io[name] = { ...state.io[name], output: parsePayload(d.output) };
    state.open = state.open.filter((n) => n !== name);
  } else if (isStateFailure(t)) {
    const target = name ?? state.open[state.open.length - 1];
    if (target) state.status[target] = 'failed';
  } else if (t === 'ExecutionStarted') {
    state.execution = 'RUNNING';
  } else if (t === 'ExecutionSucceeded') {
    state.execution = 'SUCCEEDED';
  } else if (t === 'ExecutionFailed' || t === 'ExecutionAborted' || t === 'ExecutionTimedOut') {
    state.execution = t === 'ExecutionFailed' ? 'FAILED' : t === 'ExecutionAborted' ? 'ABORTED' : 'TIMED_OUT';
    for (const n of state.open) state.status[n] = 'failed';
    state.open = [];
  }
  return state;
}

export const deriveRunState = (events: HistoryEvent[]): RunState => events.reduce(applyEvent, initialRunState());

/** Maps the SSE `end` event status onto an ExecStatus. */
export function execStatusFromEnd(status: unknown): ExecStatus | undefined {
  const s = typeof status === 'string' ? status.toUpperCase() : '';
  return (['SUCCEEDED', 'FAILED', 'TIMED_OUT', 'ABORTED'] as string[]).includes(s) ? (s as ExecStatus) : undefined;
}
