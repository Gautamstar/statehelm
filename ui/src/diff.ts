/** Small structural JSON diff producing flat, path-addressed changes. */

export type DiffKind = 'added' | 'removed' | 'changed';

export interface DiffEntry {
  /** JSON path such as `$.order.items[1].qty`. */
  path: string;
  kind: DiffKind;
  before?: unknown;
  after?: unknown;
}

const isContainer = (v: unknown): v is Record<string, unknown> | unknown[] => typeof v === 'object' && v !== null;

const childPath = (base: string, key: string | number): string =>
  typeof key === 'number' ? `${base}[${key}]` : /^[A-Za-z_][A-Za-z0-9_]*$/.test(key) ? `${base}.${key}` : `${base}['${key}']`;

/** Returns the minimal set of leaf-level differences between `before` and `after`. */
export function diffJson(before: unknown, after: unknown, path = '$'): DiffEntry[] {
  if (Object.is(before, after)) return [];
  const bothArrays = Array.isArray(before) && Array.isArray(after);
  const bothObjects = isContainer(before) && isContainer(after) && !Array.isArray(before) && !Array.isArray(after);
  if (!bothArrays && !bothObjects) return [{ path, kind: 'changed', before, after }];
  const b = before as Record<string, unknown>;
  const a = after as Record<string, unknown>;
  const keys = [...new Set([...Object.keys(b), ...Object.keys(a)])];
  const out: DiffEntry[] = [];
  for (const key of keys) {
    const p = childPath(path, bothArrays ? Number(key) : key);
    if (!(key in a)) out.push({ path: p, kind: 'removed', before: b[key] });
    else if (!(key in b)) out.push({ path: p, kind: 'added', after: a[key] });
    else out.push(...diffJson(b[key], a[key], p));
  }
  return out;
}
