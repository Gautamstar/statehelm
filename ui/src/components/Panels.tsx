import { useEffect, useRef, useState } from 'react';
import type { ExecutionSummary, StateMachineSummary } from '../api';
import { detailsOf, type ExecStatus, type HistoryEvent, type RunStatus, type StateIo } from '../events';
import { EXEC_ICON, EXEC_LABEL, RUN_ICON, RUN_LABEL, execClass } from '../status';
import { DiffView, JsonBlock } from './JsonView';

export function StatusChip({ status }: { status: ExecStatus }) {
  const cls = execClass(status);
  return (
    <span className={`chip status-${cls}`} role="status" aria-live="polite">
      <span aria-hidden="true">{EXEC_ICON[status]}</span> Execution: {EXEC_LABEL[status]}
    </span>
  );
}

export function MachineList(props: { machines: StateMachineSummary[]; selected?: string; onSelect: (arn: string) => void; error?: string }) {
  return (
    <nav aria-label="State machines">
      <h2>State machines</h2>
      {props.error && <p className="error" role="alert">{props.error}</p>}
      <ul className="list">
        {props.machines.map((m) => (
          <li key={m.stateMachineArn}>
            <button type="button" aria-current={props.selected === m.stateMachineArn} onClick={() => props.onSelect(m.stateMachineArn)}>
              {m.name}
            </button>
          </li>
        ))}
        {props.machines.length === 0 && !props.error && <li className="muted">None yet.</li>}
      </ul>
    </nav>
  );
}

export function ExecutionList(props: { executions: ExecutionSummary[]; selected?: string; onSelect: (arn: string) => void; onRefresh: () => void }) {
  return (
    <section aria-label="Executions">
      <div className="row">
        <h2>Executions</h2>
        <button type="button" className="ghost" onClick={props.onRefresh}>Refresh</button>
      </div>
      <ul className="list">
        {props.executions.map((e) => {
          const st = (e.status === 'RUNNING' ? 'RUNNING' : e.status) as ExecStatus;
          return (
            <li key={e.executionArn}>
              <button type="button" aria-current={props.selected === e.executionArn} onClick={() => props.onSelect(e.executionArn)}>
                <span aria-hidden="true">{EXEC_ICON[st] ?? '?'}</span> {e.name} <span className="muted">{EXEC_LABEL[st] ?? e.status}</span>
              </button>
            </li>
          );
        })}
        {props.executions.length === 0 && <li className="muted">No executions.</li>}
      </ul>
    </section>
  );
}

export function StartDialog(props: { open: boolean; machineName: string; onClose: () => void; onStart: (input: string) => Promise<void> }) {
  const ref = useRef<HTMLDialogElement>(null);
  const [text, setText] = useState('{\n  "amount": 150\n}');
  const [busy, setBusy] = useState(false);
  const [serverError, setServerError] = useState<string>();

  useEffect(() => {
    const d = ref.current;
    if (!d) return;
    if (props.open && !d.open) d.showModal();
    if (!props.open && d.open) d.close();
  }, [props.open]);

  let validation: string | undefined;
  try {
    JSON.parse(text);
  } catch (e) {
    validation = (e as Error).message;
  }

  const submit = async () => {
    setBusy(true);
    setServerError(undefined);
    try {
      await props.onStart(text);
    } catch (e) {
      setServerError((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <dialog ref={ref} onClose={props.onClose} aria-labelledby="start-title">
      <h2 id="start-title">Start {props.machineName}</h2>
      <label htmlFor="start-input">Input (JSON)</label>
      <textarea id="start-input" value={text} spellCheck={false} rows={10} aria-invalid={!!validation} aria-describedby="start-err" onChange={(e) => setText(e.target.value)} />
      <p id="start-err" className={validation ? 'error' : 'ok'} role="status">
        {validation ? `✕ Invalid JSON: ${validation}` : '✓ Valid JSON'}
      </p>
      {serverError && <p className="error" role="alert">{serverError}</p>}
      <div className="row end">
        <button type="button" className="ghost" onClick={props.onClose}>Cancel</button>
        <button type="button" className="primary" disabled={!!validation || busy} onClick={submit}>{busy ? 'Starting…' : 'Start execution'}</button>
      </div>
    </dialog>
  );
}

export function NodePanel(props: { name?: string; status: RunStatus; io?: StateIo }) {
  if (!props.name) return <section aria-label="State details"><h2>State details</h2><p className="muted">Select a state in the graph.</p></section>;
  const io = props.io ?? {};
  return (
    <section aria-label="State details">
      <h2>{props.name}</h2>
      <p className={`chip status-${props.status}`}><span aria-hidden="true">{RUN_ICON[props.status]}</span> {RUN_LABEL[props.status]}</p>
      <JsonBlock title="Input" value={io.input} />
      <JsonBlock title="Output" value={io.output} />
      <h4>Diff (input → output)</h4>
      <DiffView before={io.input} after={io.output} />
    </section>
  );
}

export function EventLog({ events }: { events: HistoryEvent[] }) {
  const endRef = useRef<HTMLLIElement>(null);
  useEffect(() => { endRef.current?.scrollIntoView?.({ block: 'nearest' }); }, [events.length]);
  return (
    <section aria-label="Event log">
      <h2>Event log <span className="muted">({events.length})</span></h2>
      <ol className="log" tabIndex={0}>
        {events.map((e, i) => {
          const d = detailsOf(e);
          const name = typeof d.name === 'string' ? ` · ${d.name}` : '';
          const failed = e.type.endsWith('Failed') || e.type.endsWith('TimedOut');
          return (
            <li key={`${e.id ?? i}`} className={failed ? 'log-fail' : undefined}>
              <span className="muted">#{e.id ?? i + 1}</span> {failed && <span aria-hidden="true">✕ </span>}{e.type}{name}
            </li>
          );
        })}
        <li ref={endRef} aria-hidden="true" />
      </ol>
    </section>
  );
}
