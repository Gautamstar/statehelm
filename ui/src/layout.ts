import dagre from '@dagrejs/dagre';
import { MarkerType, type Edge, type Node } from '@xyflow/react';
import type { GraphEdge, GraphNode, ParsedGraph } from './asl';

export const NODE_W = 190;
export const NODE_H = 56;
const GROUP_PAD = 28;
const GROUP_HEADER = 40;
const COLLAPSED_H = 56;

export interface FlowNodeData extends Record<string, unknown> {
  name: string;
  stateType: GraphNode['type'];
  isStart: boolean;
  isGroup: boolean;
  collapsed: boolean;
}

export type FlowNode = Node<FlowNodeData>;

interface Box { w: number; h: number }

/** Children of a node id (undefined = top level). */
const childrenOf = (g: ParsedGraph, parent: string | undefined) => g.nodes.filter((n) => n.parent === parent);

const isGroupType = (n: GraphNode) => n.type === 'Parallel' || n.type === 'Map';

function sizeOf(n: GraphNode, collapsed: Set<string>, inner: Map<string, Box>): Box {
  if (isGroupType(n) && !collapsed.has(n.id) && inner.has(n.id)) return inner.get(n.id)!;
  return { w: NODE_W, h: isGroupType(n) ? COLLAPSED_H : NODE_H };
}

/** Lays out one scope with dagre; returns positions (top-left) and the bounding box. */
function layoutScope(g: ParsedGraph, parent: string | undefined, collapsed: Set<string>, inner: Map<string, Box>) {
  const nodes = childrenOf(g, parent);
  const ids = new Set(nodes.map((n) => n.id));
  const dg = new dagre.graphlib.Graph({ multigraph: true });
  dg.setGraph({ rankdir: 'TB', nodesep: 36, ranksep: 56, marginx: 0, marginy: 0 });
  dg.setDefaultEdgeLabel(() => ({}));
  for (const n of nodes) {
    const { w, h } = sizeOf(n, collapsed, inner);
    dg.setNode(n.id, { width: w, height: h });
  }
  for (const e of g.edges) {
    if (ids.has(e.source) && ids.has(e.target)) {
      dg.setEdge(e.source, e.target, { width: e.label ? Math.min(160, e.label.length * 6) : 0, height: e.label ? 16 : 0 }, e.id);
    }
  }
  dagre.layout(dg);
  const pos = new Map<string, { x: number; y: number }>();
  let w = 0;
  let h = 0;
  for (const n of nodes) {
    const d = dg.node(n.id);
    pos.set(n.id, { x: d.x - d.width / 2, y: d.y - d.height / 2 });
    w = Math.max(w, d.x + d.width / 2);
    h = Math.max(h, d.y + d.height / 2);
  }
  return { pos, box: { w, h } };
}

/** Resolves an edge endpoint to the nearest visible node (a collapsed group hides its descendants). */
function visibleId(g: ParsedGraph, id: string, hidden: Set<string>): string {
  let cur = g.nodes.find((n) => n.id === id);
  let result = id;
  while (cur) {
    if (hidden.has(cur.id)) result = cur.id;
    cur = cur.parent ? g.nodes.find((n) => n.id === cur!.parent) : undefined;
  }
  return result;
}

/** Computes React Flow nodes and edges. Collapsed groups render as single nodes. */
export function layoutGraph(g: ParsedGraph, collapsedIds: Set<string>): { nodes: FlowNode[]; edges: Edge[] } {
  const collapsed = collapsedIds;
  const inner = new Map<string, Box>();
  const scopePos = new Map<string | undefined, Map<string, { x: number; y: number }>>();

  // Deepest groups first so a parent knows its children's boxes.
  const groups = g.nodes.filter(isGroupType);
  const depth = (n: GraphNode): number => (n.parent ? 1 + depth(g.nodes.find((p) => p.id === n.parent)!) : 0);
  for (const grp of [...groups].sort((a, b) => depth(b) - depth(a))) {
    if (collapsed.has(grp.id)) continue;
    const { pos, box } = layoutScope(g, grp.id, collapsed, inner);
    scopePos.set(grp.id, pos);
    inner.set(grp.id, { w: Math.max(NODE_W, box.w + GROUP_PAD * 2), h: box.h + GROUP_PAD + GROUP_HEADER });
  }
  scopePos.set(undefined, layoutScope(g, undefined, collapsed, inner).pos);

  const hidden = new Set<string>();
  for (const n of g.nodes) {
    let p = n.parent;
    while (p) {
      if (collapsed.has(p)) hidden.add(n.id);
      p = g.nodes.find((x) => x.id === p)?.parent;
    }
  }

  const nodes: FlowNode[] = [];
  const emit = (parent: string | undefined) => {
    for (const n of childrenOf(g, parent)) {
      if (hidden.has(n.id)) continue;
      const pos = scopePos.get(parent)!.get(n.id)!;
      const isGroup = isGroupType(n);
      const open = isGroup && !collapsed.has(n.id);
      const size = sizeOf(n, collapsed, inner);
      nodes.push({
        id: n.id,
        type: isGroup ? 'group-state' : 'state',
        position: parent ? { x: pos.x + GROUP_PAD, y: pos.y + GROUP_HEADER } : pos,
        parentId: parent,
        extent: parent ? 'parent' : undefined,
        data: { name: n.name, stateType: n.type, isStart: n.isStart, isGroup, collapsed: !open && isGroup },
        style: { width: size.w, height: size.h },
      });
      if (open) emit(n.id);
    }
  };
  emit(undefined);

  const edges: Edge[] = [];
  const seen = new Set<string>();
  for (const e of g.edges) {
    const edge = toFlowEdge(e, visibleId(g, e.source, hidden), visibleId(g, e.target, hidden));
    if (edge.source === edge.target && hidden.has(edge.source)) continue;
    if (seen.has(edge.id)) continue;
    seen.add(edge.id);
    edges.push(edge);
  }
  return { nodes, edges };
}

function toFlowEdge(e: GraphEdge, source: string, target: string): Edge {
  const catchEdge = e.kind === 'catch';
  return {
    id: e.id,
    source,
    target,
    label: e.label,
    type: 'smoothstep',
    markerEnd: { type: MarkerType.ArrowClosed },
    className: `edge-${e.kind}`,
    style: catchEdge ? { stroke: '#c0261c', strokeDasharray: '6 4', strokeWidth: 2 } : { strokeWidth: 1.6 },
    labelStyle: catchEdge ? { fill: '#c0261c' } : undefined,
    data: { kind: e.kind },
  };
}
