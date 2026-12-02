import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { describeStateMachine, eventsUrl, listExecutions, listStateMachines, startExecution, type ExecutionSummary, type StateMachineSummary } from './api';
import { parseAsl, type ParsedGraph } from './asl';
import { Graph } from './components/Graph';
import { EventLog, ExecutionList, MachineList, NodePanel, StartDialog, StatusChip } from './components/Panels';
import { applyEvent, execStatusFromEnd, initialRunState, type HistoryEvent, type RunState } from './events';
import { openStream } from './stream';

export default function App() {
  const [machines, setMachines] = useState<StateMachineSummary[]>([]);
  const [machineError, setMachineError] = useState<string>();
  const [machineArn, setMachineArn] = useState<string>();
  const [graph, setGraph] = useState<ParsedGraph>();
  const [graphError, setGraphError] = useState<string>();
  const [collapsed, setCollapsed] = useState<Set<string>>(new Set());
  const [executions, setExecutions] = useState<ExecutionSummary[]>([]);
  const [execArn, setExecArn] = useState<string>();
  const [events, setEvents] = useState<HistoryEvent[]>([]);
  const [run, setRun] = useState<RunState>(initialRunState());
  const [selected, setSelected] = useState<string>();
  const [dialog, setDialog] = useState(false);
  const seen = useRef(new Set<string>());

  const machine = machines.find((m) => m.stateMachineArn === machineArn);

  useEffect(() => {
    listStateMachines().then(setMachines).catch((e: Error) => setMachineError(`Cannot load state machines: ${e.message}`));
  }, []);

  const refreshExecutions = useCallback((arn: string | undefined = machineArn) => {
    if (arn) listExecutions(arn).then(setExecutions).catch(() => setExecutions([]));
  }, [machineArn]);

  const selectMachine = useCallback((arn: string) => {
    setMachineArn(arn);
    setExecArn(undefined);
    setEvents([]);
    setRun(initialRunState());
    setSelected(undefined);
    setCollapsed(new Set());
    setGraphError(undefined);
    describeStateMachine(arn)
      .then((d) => setGraph(parseAsl(d.definition)))
      .catch((e: Error) => { setGraph(undefined); setGraphError(`Cannot render definition: ${e.message}`); });
    listExecutions(arn).then(setExecutions).catch(() => setExecutions([]));
  }, []);

  // Live view: open the SSE stream; the server replays history first.
  useEffect(() => {
    if (!execArn) return;
    seen.current = new Set();
    setEvents([]);
    setRun(initialRunState());
    const close = openStream(eventsUrl(execArn), {
      onEvent: (ev) => {
        const key = String(ev.id ?? `${ev.type}:${seen.current.size}`);
        if (seen.current.has(key)) return;
        seen.current.add(key);
        setEvents((prev) => [...prev, ev]);
        setRun((prev) => applyEvent(prev, ev));
      },
      onEnd: (payload) => {
        const status = execStatusFromEnd(payload.status);
        if (status) setRun((prev) => ({ ...prev, execution: status }));
        refreshExecutions();
      },
    });
    return close;
  }, [execArn, refreshExecutions]);

  const statusOf = useCallback((name: string) => run.status[name] ?? 'idle', [run.status]);
  const toggle = useCallback((id: string) => setCollapsed((prev) => {
    const next = new Set(prev);
    if (!next.delete(id)) next.add(id);
    return next;
  }), []);

  const onStart = async (input: string) => {
    if (!machineArn) return;
    const res = await startExecution(machineArn, input);
    setDialog(false);
    setExecArn(res.executionArn);
    refreshExecutions();
  };

  const selectedStatus = useMemo(() => (selected ? statusOf(selected) : 'idle'), [selected, statusOf]);

  return (
    <div className="app">
      <header>
        <h1>Statehelm Studio</h1>
        {machine && <span className="muted">{machine.name}</span>}
        {execArn && <StatusChip status={run.execution} />}
        <span className="spacer" />
        <button type="button" className="primary" disabled={!machineArn} onClick={() => setDialog(true)}>Start execution</button>
      </header>
      <main>
        <aside className="left">
          <MachineList machines={machines} selected={machineArn} onSelect={selectMachine} error={machineError} />
          {machineArn && <ExecutionList executions={executions} selected={execArn} onSelect={setExecArn} onRefresh={() => refreshExecutions()} />}
        </aside>
        <section className="canvas" aria-label="State machine graph">
          {graph ? (
            <Graph graph={graph} collapsed={collapsed} statusOf={statusOf} selected={selected} onSelect={setSelected} onToggle={toggle} />
          ) : (
            <p className="muted pad">{graphError ?? 'Pick a state machine to see its graph.'}</p>
          )}
        </section>
        <aside className="right">
          <NodePanel name={selected} status={selectedStatus} io={selected ? run.io[selected] : undefined} />
          {execArn && <EventLog events={events} />}
        </aside>
      </main>
      <StartDialog open={dialog} machineName={machine?.name ?? ''} onClose={() => setDialog(false)} onStart={onStart} />
    </div>
  );
}
