import { describe, expect, it } from 'vitest';
import { parseAsl, describeRule } from '../asl';

const all = {
  StartAt: 'A',
  States: {
    A: { Type: 'Pass', Next: 'T' },
    T: { Type: 'Task', Resource: 'x', Next: 'W', Catch: [{ ErrorEquals: ['States.ALL', 'Boom'], Next: 'F' }] },
    W: { Type: 'Wait', Seconds: 1, Next: 'C' },
    C: {
      Type: 'Choice',
      Choices: [
        { Variable: '$.n', NumericGreaterThan: 5, Next: 'S' },
        { And: [{ Variable: '$.a', IsPresent: true }, { Variable: '$.b', StringEquals: 'x' }], Next: 'S' },
      ],
      Default: 'F',
    },
    S: { Type: 'Succeed' },
    F: { Type: 'Fail', Error: 'E' },
  },
};

describe('parseAsl', () => {
  it('creates a node per state type and flags start/end', () => {
    const g = parseAsl(JSON.stringify(all));
    expect(g.nodes.map((n) => [n.name, n.type])).toEqual([
      ['A', 'Pass'], ['T', 'Task'], ['W', 'Wait'], ['C', 'Choice'], ['S', 'Succeed'], ['F', 'Fail'],
    ]);
    expect(g.nodes.find((n) => n.name === 'A')?.isStart).toBe(true);
    expect(g.nodes.find((n) => n.name === 'S')?.isEnd).toBe(true);
  });

  it('draws solid next edges and dashed-kind catch edges with labels', () => {
    const g = parseAsl(all);
    expect(g.edges.filter((e) => e.kind === 'next').map((e) => `${e.source}>${e.target}`)).toEqual(['A>T', 'T>W', 'W>C']);
    const c = g.edges.find((e) => e.kind === 'catch')!;
    expect([c.source, c.target, c.label]).toEqual(['T', 'F', 'Catch: States.ALL, Boom']);
  });

  it('labels one edge per Choice rule plus Default', () => {
    const edges = parseAsl(all).edges.filter((e) => e.source === 'C');
    expect(edges.map((e) => [e.kind, e.target, e.label])).toEqual([
      ['choice', 'S', '$.n > 5'],
      ['choice', 'S', 'And(2)'],
      ['default', 'F', 'Default'],
    ]);
  });

  it('nests Parallel branches under the group node', () => {
    const g = parseAsl({
      StartAt: 'P',
      States: {
        P: {
          Type: 'Parallel', End: true,
          Branches: [
            { StartAt: 'X', States: { X: { Type: 'Pass', End: true } } },
            { StartAt: 'X', States: { X: { Type: 'Task', Resource: 'r', Next: 'Y' }, Y: { Type: 'Succeed' } } },
          ],
        },
      },
    });
    const kids = g.nodes.filter((n) => n.parent === 'P');
    expect(kids.map((n) => n.id)).toEqual(['P/branch0/X', 'P/branch1/X', 'P/branch1/Y']);
    expect(g.edges.map((e) => [e.source, e.target])).toEqual([['P/branch1/X', 'P/branch1/Y']]);
  });

  it('nests Map ItemProcessor and legacy Iterator', () => {
    for (const key of ['ItemProcessor', 'Iterator']) {
      const g = parseAsl({
        StartAt: 'M',
        States: { M: { Type: 'Map', End: true, [key]: { StartAt: 'I', States: { I: { Type: 'Pass', End: true } } } } },
      });
      expect(g.nodes.map((n) => [n.id, n.parent])).toEqual([['M', undefined], ['M/I', 'M']]);
    }
  });

  it('describes Not, Is* and unknown rules', () => {
    expect(describeRule({ Not: { Variable: '$.a', BooleanEquals: true } })).toBe('Not($.a == true)');
    expect(describeRule({ Variable: '$.a', IsNull: true })).toBe('$.a IsNull: true');
  });

  it('rejects malformed definitions', () => {
    expect(() => parseAsl('{')).toThrow();
    expect(() => parseAsl('{"StartAt":"A"}')).toThrow(/States/);
  });
});
