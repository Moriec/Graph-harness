import { useMemo, useState } from 'react';

// Bound DOM size even for generated files.
export function PatchPreview({ diff, expanded }: { diff: string; expanded?: boolean }) {
  const [offset, setOffset] = useState(0);
  const lines = useMemo(() => diff.split('\n'), [diff]);
  const size = 200;
  return (
    <details className="patch-preview" open={expanded}>
      <summary>Diff патча · строк {lines.length}</summary>
      {lines.length > size && (
        <nav aria-label="Страницы изменений">
          <button disabled={!offset} onClick={() => setOffset(offset - size)}>
            Назад
          </button>
          <span aria-live="polite">
            {offset + 1}–{Math.min(offset + size, lines.length)} из {lines.length}
          </span>
          <button disabled={offset + size >= lines.length} onClick={() => setOffset(offset + size)}>
            Далее
          </button>
        </nav>
      )}
      <pre key={offset} className="patch-diff" tabIndex={0}>
        {lines.slice(offset, offset + size).map((line, i) => (
          <span key={i} data-change={/^(---|\+\+\+|@@|diff )/.test(line) ? 'header' : line[0]}>
            {line}
          </span>
        ))}
      </pre>
    </details>
  );
}
