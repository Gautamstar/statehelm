import { describe, expect, it } from 'vitest';
import { diffJson } from '../diff';

describe('diffJson', () => {
  it('returns nothing for equal values', () => {
    expect(diffJson({ a: [1, { b: 2 }] }, { a: [1, { b: 2 }] })).toEqual([]);
  });
  it('reports added, removed and changed paths', () => {
    const d = diffJson({ keep: 1, gone: 2, chg: 'a', nest: { x: 1 } }, { keep: 1, chg: 'b', add: true, nest: { x: 2 } });
    expect(d.map((e) => `${e.kind}:${e.path}`).sort()).toEqual(['added:$.add', 'changed:$.chg', 'changed:$.nest.x', 'removed:$.gone']);
  });
  it('diffs arrays by index and handles type changes', () => {
    expect(diffJson([1, 2], [1, 3, 4]).map((e) => `${e.kind}:${e.path}`)).toEqual(['changed:$[1]', 'added:$[2]']);
    expect(diffJson({ a: 1 }, [1])).toEqual([{ path: '$', kind: 'changed', before: { a: 1 }, after: [1] }]);
    expect(diffJson(null, { a: 1 })[0].kind).toBe('changed');
  });
  it('quotes awkward keys', () => {
    expect(diffJson({ 'a-b': 1 }, { 'a-b': 2 })[0].path).toBe("$['a-b']");
  });
});
