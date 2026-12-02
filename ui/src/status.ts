import type { ExecStatus, RunStatus } from './events';

export const RUN_LABEL: Record<RunStatus, string> = {
  idle: 'Idle',
  running: 'Running',
  succeeded: 'Succeeded',
  failed: 'Failed',
  caught: 'Caught',
};

/** Icons make status readable without color. */
export const RUN_ICON: Record<RunStatus, string> = {
  idle: '○',
  running: '◔',
  succeeded: '✓',
  failed: '✕',
  caught: '⚠',
};

export const EXEC_LABEL: Record<ExecStatus, string> = {
  CONNECTING: 'Connecting',
  RUNNING: 'Running',
  SUCCEEDED: 'Succeeded',
  FAILED: 'Failed',
  TIMED_OUT: 'Timed out',
  ABORTED: 'Aborted',
};

export const EXEC_ICON: Record<ExecStatus, string> = {
  CONNECTING: '…',
  RUNNING: '◔',
  SUCCEEDED: '✓',
  FAILED: '✕',
  TIMED_OUT: '⏱',
  ABORTED: '■',
};

export const execClass = (s: ExecStatus): RunStatus =>
  s === 'RUNNING' ? 'running' : s === 'SUCCEEDED' ? 'succeeded' : s === 'CONNECTING' ? 'idle' : 'failed';
