import { diffJson, type DiffKind } from '../diff';

const SYMBOL: Record<DiffKind, string> = { added: '+', removed: '−', changed: '~' };
const WORD: Record<DiffKind, string> = { added: 'added', removed: 'removed', changed: 'changed' };

export const pretty = (v: unknown): string => (v === undefined ? '(none)' : JSON.stringify(v, null, 2));

export function JsonBlock({ title, value }: { title: string; value: unknown }) {
  return (
    <section>
      <h4>{title}</h4>
      <pre className="json" tabIndex={0}>{pretty(value)}</pre>
    </section>
  );
}

/** Lists added, removed and changed paths between input and output. */
export function DiffView({ before, after }: { before: unknown; after: unknown }) {
  if (before === undefined || after === undefined) {
    return <p className="muted">Diff appears once the state has both Input and Output.</p>;
  }
  const entries = diffJson(before, after);
  if (entries.length === 0) return <p className="muted">No differences: output equals input.</p>;
  return (
    <ul className="diff" aria-label="Input to output differences">
      {entries.map((e) => (
        <li key={`${e.kind}:${e.path}`} className={`diff-${e.kind}`}>
          <span className="diff-tag"><span aria-hidden="true">{SYMBOL[e.kind]}</span> {WORD[e.kind]}</span>
          <code>{e.path}</code>
          <span className="diff-vals">
            {e.kind !== 'added' && <del>{JSON.stringify(e.before)}</del>}
            {e.kind === 'changed' && ' → '}
            {e.kind !== 'removed' && <ins>{JSON.stringify(e.after)}</ins>}
          </span>
        </li>
      ))}
    </ul>
  );
}
