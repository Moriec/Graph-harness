import { BookOpen, ChevronRight } from 'lucide-react';
import { useEffect, useState } from 'react';
import { errorMessage } from './llm';
import type { KernelSnapshot, ProjectResource } from './project-api';
import type { MemoryHit, MemorySource } from './project-owner-api';

interface Props {
  project: ProjectResource;
  snapshot: KernelSnapshot;
  ready: boolean;
  initial?: string;
  open: (id: string) => void;
}

export function MemoryBrowser({ project, snapshot, ready, initial, open }: Props) {
  const [selected, select] = useState(initial);
  const session = snapshot.sessions.find((item) => item.id === selected) ?? snapshot.sessions[0];
  return (
    <section className="memory-workspace" aria-label="Память">
      <h2>Память</h2>
      <p>Поиск выполняется от имени выбранной сессии. Подтверждение и пропуск предложений доступны в разговоре.</p>
      {!session ? (
        <p>Начните разговор, чтобы открыть записи памяти.</p>
      ) : (
        <>
          <div className="memory-controls"><label>
            Разговор
            <select value={session.id} onChange={(event) => select(event.target.value)}>
              {snapshot.sessions.map((item, index) => (
                <option key={item.id} value={item.id}>
                  {snapshot.runs.find((run) => run.id === item.runId)?.goal ?? 'Личный разговор'} ·{' '}
                  {snapshot.graph.agents.find((agent) => agent.id === item.agentId)?.name ?? 'Агент недоступен'} ·{' '}
                  разговор {index + 1}
                </option>
              ))}
            </select>
          </label>
          <button onClick={() => open(session.id)}>Открыть разговор</button></div>
          <MemorySearch key={session.id} session={session.id} project={project} ready={ready} />
        </>
      )}
    </section>
  );
}

function MemorySearch({ project, ready, session }: Pick<Props, 'project' | 'ready'> & { session: string }) {
  const [query, setQuery] = useState('');
  const [request, setRequest] = useState<{ query: string }>();
  const [hits, setHits] = useState<MemoryHit[]>();
  const [error, setError] = useState('');
  const [source, setSource] = useState<MemorySource>();
  const [finding, setFinding] = useState('');
  useEffect(() => {
    if (!request || !ready) return;
    let active = true;
    setError('');
    setHits(undefined);
    void project.searchMemory(session, request).then(
      (result) => {
        if (active) setHits(result);
      },
      (reason) => {
        if (active) setError(errorMessage(reason, 'Поиск недоступен.'));
      },
    );
    return () => {
      active = false;
    };
  }, [project, ready, session, request]);
  useEffect(() => {
    if (!finding || !ready) return;
    let active = true;
    setError('');
    void project.memorySource(session, finding).then(
      (result) => {
        if (active) setSource(result);
      },
      (reason) => {
        if (active) setError(errorMessage(reason, 'Источник недоступен.'));
      },
    );
    return () => {
      active = false;
    };
  }, [project, ready, session, finding]);
  return (
    <>
      <form
        className="graph-form memory-controls"
        onSubmit={(event) => {
          event.preventDefault();
          if (!query.trim() || !ready) return;
          setFinding('');
          setSource(undefined);
          setRequest({ query: query.trim() });
        }}
      >
        <label>
          Поиск по памяти
          <input required type="search" value={query} onChange={(event) => setQuery(event.target.value)} />
        </label>
        <button className="primary" disabled={!ready || !query.trim()}>
          Найти записи
        </button>
      </form>
      {error && <p role="alert">{error}</p>}
      {ready && request && !error && !hits && <p role="status">Ищем записи…</p>}
      {hits && !hits.length && <p role="status">Записей не найдено</p>}
      {!!hits?.length && <h3 className="results-heading">Сохранённые записи · {hits.length}</h3>}
      {hits?.map(({ finding: item }) => (
        <article className="surface memory-result" key={item.id}>
          <BookOpen/><p>{item.text}</p>
          {item.sourceMessageId && (
            <button
              disabled={!ready}
              aria-expanded={finding === item.id}
              onClick={() => {
                setError('');
                setSource(undefined);
                setFinding(finding === item.id ? '' : item.id);
              }}
            >
              Источник<ChevronRight/>
            </button>
          )}
          {finding === item.id &&
            (source ? (
              <blockquote>{source.message.text}</blockquote>
            ) : (
              ready && !error && <p role="status">Загрузка источника…</p>
            ))}
        </article>
      ))}
    </>
  );
}
