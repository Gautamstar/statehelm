import { Background, Controls, ReactFlow, ReactFlowProvider, type NodeMouseHandler } from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { useMemo } from 'react';
import type { ParsedGraph } from '../asl';
import type { RunStatus } from '../events';
import { layoutGraph } from '../layout';
import { GraphUiContext, GroupNode, StateNode } from './StateNode';

const nodeTypes = { state: StateNode, 'group-state': GroupNode };

interface Props {
  graph: ParsedGraph;
  collapsed: Set<string>;
  statusOf: (name: string) => RunStatus;
  selected?: string;
  onSelect: (name: string) => void;
  onToggle: (id: string) => void;
}

export function Graph({ graph, collapsed, statusOf, selected, onSelect, onToggle }: Props) {
  const { nodes, edges } = useMemo(() => layoutGraph(graph, collapsed), [graph, collapsed]);
  const ui = useMemo(() => ({ statusOf, selected, toggle: onToggle }), [statusOf, selected, onToggle]);
  const click: NodeMouseHandler = (_e, node) => onSelect(String(node.data.name));
  return (
    <GraphUiContext.Provider value={ui}>
      <ReactFlowProvider>
        <ReactFlow
          key={graph.nodes.map((n) => n.id).join('|') + [...collapsed].join(',')}
          nodes={nodes}
          edges={edges}
          nodeTypes={nodeTypes}
          onNodeClick={click}
          nodesDraggable={false}
          nodesConnectable={false}
          fitView
          fitViewOptions={{ padding: 0.15 }}
          minZoom={0.2}
          proOptions={{ hideAttribution: true }}
        >
          <Background />
          <Controls showInteractive={false} />
        </ReactFlow>
      </ReactFlowProvider>
    </GraphUiContext.Provider>
  );
}
