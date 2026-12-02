/** Parses an ASL definition into a flat graph description (no layout). */

export type StateType = 'Task' | 'Pass' | 'Wait' | 'Choice' | 'Succeed' | 'Fail' | 'Parallel' | 'Map';
export type EdgeKind = 'next' | 'catch' | 'choice' | 'default';

export interface GraphNode {
  /** Unique id; top-level states use their name, nested ones a path. */
  id: string;
  /** The ASL state name (what execution events refer to). */
  name: string;
  type: StateType;
  /** Id of the enclosing Parallel/Map node, if any. */
  parent?: string;
  isStart: boolean;
  isEnd: boolean;
}

export interface GraphEdge {
  id: string;
  source: string;
  target: string;
  kind: EdgeKind;
  label?: string;
}

export interface ParsedGraph {
  nodes: GraphNode[];
  edges: GraphEdge[];
}

type Json = Record<string, unknown>;

const STATE_TYPES: readonly string[] = ['Task', 'Pass', 'Wait', 'Choice', 'Succeed', 'Fail', 'Parallel', 'Map'];

const isObject = (v: unknown): v is Json => typeof v === 'object' && v !== null && !Array.isArray(v);

/** Parses a definition (JSON string or object). Throws on malformed JSON or missing States. */
export function parseAsl(definition: string | object): ParsedGraph {
  const root = typeof definition === 'string' ? JSON.parse(definition) : definition;
  if (!isObject(root) || !isObject(root.States)) throw new Error('Definition has no States object');
  const graph: ParsedGraph = { nodes: [], edges: [] };
  addScope(graph, root, undefined, '');
  return graph;
}

function addScope(graph: ParsedGraph, scope: Json, parent: string | undefined, prefix: string): void {
  const states = scope.States as Json;
  const idOf = (name: string) => (prefix ? `${prefix}/${name}` : name);
  for (const [name, raw] of Object.entries(states)) {
    if (!isObject(raw) || typeof raw.Type !== 'string' || !STATE_TYPES.includes(raw.Type)) continue;
    const type = raw.Type as StateType;
    const id = idOf(name);
    graph.nodes.push({
      id,
      name,
      type,
      parent,
      isStart: scope.StartAt === name,
      isEnd: raw.End === true || type === 'Succeed' || type === 'Fail',
    });
    addEdges(graph, id, raw, idOf);
    if (type === 'Parallel' && Array.isArray(raw.Branches)) {
      raw.Branches.forEach((branch, i) => {
        if (isObject(branch) && isObject(branch.States)) addScope(graph, branch, id, `${id}/branch${i}`);
      });
    }
    if (type === 'Map') {
      const inner = raw.ItemProcessor ?? raw.Iterator;
      if (isObject(inner) && isObject(inner.States)) addScope(graph, inner, id, id);
    }
  }
}

function addEdges(graph: ParsedGraph, id: string, state: Json, idOf: (n: string) => string): void {
  const push = (target: unknown, kind: EdgeKind, label?: string) => {
    if (typeof target !== 'string') return;
    graph.edges.push({ id: `${id}->${kind}:${graph.edges.length}`, source: id, target: idOf(target), kind, label });
  };
  if (state.Type === 'Choice') {
    if (Array.isArray(state.Choices)) {
      for (const rule of state.Choices) if (isObject(rule)) push(rule.Next, 'choice', describeRule(rule));
    }
    push(state.Default, 'default', 'Default');
    return;
  }
  push(state.Next, 'next');
  if (Array.isArray(state.Catch)) {
    for (const c of state.Catch) {
      if (!isObject(c)) continue;
      const errors = Array.isArray(c.ErrorEquals) ? c.ErrorEquals.join(', ') : '';
      push(c.Next, 'catch', errors ? `Catch: ${errors}` : 'Catch');
    }
  }
}

const COMPARISONS: Record<string, string> = {
  StringEquals: '==', StringLessThan: '<', StringGreaterThan: '>', StringLessThanEquals: '<=', StringGreaterThanEquals: '>=',
  NumericEquals: '==', NumericLessThan: '<', NumericGreaterThan: '>', NumericLessThanEquals: '<=', NumericGreaterThanEquals: '>=',
  BooleanEquals: '==', TimestampEquals: '==', TimestampLessThan: '<', TimestampGreaterThan: '>',
  TimestampLessThanEquals: '<=', TimestampGreaterThanEquals: '>=',
};

/** Short human label for a Choice rule, e.g. `$.amount > 100` or `And(2)`. */
export function describeRule(rule: Json): string {
  for (const op of ['And', 'Or'] as const) {
    if (Array.isArray(rule[op])) return `${op}(${rule[op].length})`;
  }
  if (isObject(rule.Not)) return `Not(${describeRule(rule.Not)})`;
  const variable = typeof rule.Variable === 'string' ? rule.Variable : '$';
  for (const [key, symbol] of Object.entries(COMPARISONS)) {
    if (key in rule) return `${variable} ${symbol} ${JSON.stringify(rule[key])}`;
  }
  for (const key of Object.keys(rule)) {
    if (key.startsWith('Is') || key.endsWith('Matches')) return `${variable} ${key}: ${JSON.stringify(rule[key])}`;
  }
  return variable;
}
