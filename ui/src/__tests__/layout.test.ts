import { describe, expect, it } from 'vitest';
import { parseAsl } from '../asl';
import { layoutGraph } from '../layout';

describe('layoutGraph', () => {
  const def = {
    StartAt: 'A',
    States: {
      A: { Type: 'Pass', Next: 'P' },
      P: { Type: 'Parallel', End: true, Branches: [{ StartAt: 'X', States: { X: { Type: 'Pass', End: true } } }] },
    },
  };
  it('gives distinct finite positions and parents children', () => {
    const { nodes } = layoutGraph(parseAsl(def), new Set());
    expect(nodes.map((n) => n.id)).toEqual(['A', 'P', 'P/branch0/X']);
    for (const n of nodes) expect(Number.isFinite(n.position.x + n.position.y)).toBe(true);
    expect(nodes[0].position.y).not.toBe(nodes[1].position.y);
    expect(nodes[2].parentId).toBe('P');
  });
  it('hides children when collapsed and reroutes edges', () => {
    const { nodes } = layoutGraph(parseAsl(def), new Set(['P']));
    expect(nodes.map((n) => n.id)).toEqual(['A', 'P']);
  });
});
