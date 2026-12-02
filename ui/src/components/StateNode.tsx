import { Handle, Position, type NodeProps } from '@xyflow/react';
import { createContext, useContext } from 'react';
import type { RunStatus } from '../events';
import type { FlowNode } from '../layout';
import { RUN_ICON, RUN_LABEL } from '../status';

export interface GraphUi {
  statusOf: (name: string) => RunStatus;
  selected: string | undefined;
  toggle: (id: string) => void;
}

export const GraphUiContext = createContext<GraphUi>({ statusOf: () => 'idle', selected: undefined, toggle: () => {} });

interface BodyProps {
  name: string;
  stateType: string;
  status: RunStatus;
  isStart?: boolean;
}

/** Presentational node body (no React Flow dependency, so it is easy to test). */
export function NodeBody({ name, stateType, status, isStart }: BodyProps) {
  return (
    <div className={`node-body status-${status}`} data-status={status} data-testid={`node-${name}`}>
      <span className="node-icon" aria-hidden="true">{RUN_ICON[status]}</span>
      <span className="node-text">
        <span className="node-name">{name}</span>
        <span className="node-meta">{isStart ? 'Start · ' : ''}{stateType} · {RUN_LABEL[status]}</span>
      </span>
    </div>
  );
}

export function StateNode({ id, data }: NodeProps<FlowNode>) {
  const ui = useContext(GraphUiContext);
  const status = ui.statusOf(data.name);
  return (
    <div className={`node-wrap${ui.selected === data.name ? ' selected' : ''}`} aria-label={`${data.name}, ${data.stateType}, ${RUN_LABEL[status]}`}>
      <Handle type="target" position={Position.Top} />
      <NodeBody name={data.name} stateType={data.stateType} status={status} isStart={data.isStart} />
      <Handle type="source" position={Position.Bottom} />
      <span hidden>{id}</span>
    </div>
  );
}

export function GroupNode({ id, data }: NodeProps<FlowNode>) {
  const ui = useContext(GraphUiContext);
  const status = ui.statusOf(data.name);
  return (
    <div className={`group-wrap status-${status}${ui.selected === data.name ? ' selected' : ''}${data.collapsed ? ' is-collapsed' : ''}`} data-status={status}>
      <Handle type="target" position={Position.Top} />
      <div className="group-head">
        <span className="node-icon" aria-hidden="true">{RUN_ICON[status]}</span>
        <span className="node-text">
          <span className="node-name">{data.name}</span>
          <span className="node-meta">{data.stateType} · {RUN_LABEL[status]}</span>
        </span>
        <button
          type="button"
          className="nodrag nopan collapse-btn"
          aria-expanded={!data.collapsed}
          aria-label={`${data.collapsed ? 'Expand' : 'Collapse'} ${data.name}`}
          onClick={(e) => { e.stopPropagation(); ui.toggle(id); }}
        >
          {data.collapsed ? '＋ Expand' : '－ Collapse'}
        </button>
      </div>
      <Handle type="source" position={Position.Bottom} />
    </div>
  );
}
